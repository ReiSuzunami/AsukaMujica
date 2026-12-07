package bridgecore

import (
	"context"
	"errors"
	"fmt"

	"github.com/AsukaMujica/mygo-bridge/pkg/plugin"
)

// SignIn runs a single-flight, attempt-scoped sign-in for pluginID.
// A concurrent sign-in on the same pluginID returns ErrPluginBusy.
// If the plugin's VM was frozen by a previous cancelled sign-in during active
// playback, swaps in a clean VM first so the new sign-in can persist credentials
// cleanly without stale prompts or interrupting ExoPlayer's active HTTP stream.
const maxCancelledAttempts = 512

func cancelledAttemptKey(pluginID, attemptID string) string {
	return pluginID + "\x00" + attemptID
}

func (m *Manager) markCancelledAttemptLocked(pluginID, attemptID string) {
	if attemptID == "" {
		return
	}
	if m.cancelledAttempts == nil {
		m.cancelledAttempts = map[string]struct{}{}
	}
	key := cancelledAttemptKey(pluginID, attemptID)
	if _, exists := m.cancelledAttempts[key]; exists {
		return
	}
	if len(m.cancelledOrder) >= maxCancelledAttempts {
		oldest := m.cancelledOrder[0]
		m.cancelledOrder = m.cancelledOrder[1:]
		delete(m.cancelledAttempts, oldest)
	}
	m.cancelledAttempts[key] = struct{}{}
	m.cancelledOrder = append(m.cancelledOrder, key)
}

func (m *Manager) isCancelledAttemptLocked(pluginID, attemptID string) bool {
	if attemptID == "" || m.cancelledAttempts == nil {
		return false
	}
	_, ok := m.cancelledAttempts[cancelledAttemptKey(pluginID, attemptID)]
	return ok
}

func (m *Manager) SignIn(pluginID, attemptID string) (*SignInResult, error) {
	if attemptID == "" {
		attemptID = newPendingID()
	}

	var p *plugin.Plugin
	var att *signInAttempt
	var ctx context.Context
	var cancel context.CancelFunc

	for {
		m.mu.RLock()
		preCancelled := m.isCancelledAttemptLocked(pluginID, attemptID)
		m.mu.RUnlock()
		if preCancelled {
			return nil, plugin.ErrCancelled
		}
		loaded, err := m.getPlugin(pluginID)
		if err != nil {
			return nil, err
		}
		if loaded.IsStorageFrozen() {
			opMu := m.opLock(pluginID)
			opMu.Lock()
			m.mu.RLock()
			stillFrozen := m.plugins[pluginID] != nil && m.plugins[pluginID].IsStorageFrozen() && m.signIns[pluginID] == nil
			m.mu.RUnlock()
			if stillFrozen {
				_, _ = m.reloadPluginOpLocked(pluginID, false, false, false)
			}
			opMu.Unlock()
			continue
		}

		m.mu.Lock()
		if m.isCancelledAttemptLocked(pluginID, attemptID) {
			m.mu.Unlock()
			return nil, plugin.ErrCancelled
		}
		p = m.plugins[pluginID]
		waitCh := m.reloading[pluginID]
		if p == nil {
			m.mu.Unlock()
			if waitCh != nil {
				<-waitCh
				continue
			}
			return nil, fmt.Errorf("%w: %s", ErrNotFound, pluginID)
		}
		if p.IsStorageFrozen() {
			m.mu.Unlock()
			continue
		}
		if closeCh := m.closing[pluginID]; closeCh != nil {
			m.mu.Unlock()
			<-closeCh
			continue
		}
		if m.signIns[pluginID] != nil {
			m.mu.Unlock()
			return nil, fmt.Errorf("%w: sign-in already in progress for %s", ErrPluginBusy, pluginID)
		}
		ctx, cancel = context.WithCancel(context.Background())
		att = &signInAttempt{attemptID: attemptID, cancel: cancel}
		m.signIns[pluginID] = att
		m.vmWarm[pluginID] = true
		m.mu.Unlock()
		break
	}

	beforeWrites := p.StorageWrites()
	defer func() {
		cancel()
		var shouldReload bool
		for {
			m.mu.Lock()
			if m.signIns[pluginID] != att {
				m.mu.Unlock()
				break
			}
			if att.cancelDone != nil {
				doneCh := att.cancelDone
				att.cancelDone = nil
				m.mu.Unlock()
				<-doneCh
				continue
			}
			delete(m.signIns, pluginID)
			shouldReload = !m.isActiveLocked(pluginID) && m.pendingSwap[pluginID]
			m.mu.Unlock()
			break
		}
		if shouldReload {
			_ = m.applyDeferredReload(pluginID)
		}
	}()

	acc, err := p.SignInCtx(ctx, attemptID)
	mutated := p.StorageWrites() > beforeWrites
	if att.cancelled.Load() || errors.Is(err, plugin.ErrCancelled) {
		return &SignInResult{AttemptID: attemptID, StorageMutated: mutated}, plugin.ErrCancelled
	}
	if err != nil {
		return &SignInResult{AttemptID: attemptID, StorageMutated: mutated}, err
	}
	return &SignInResult{
		AttemptID:      attemptID,
		Account:        acc,
		StorageMutated: mutated,
	}, nil
}

// CancelSignIn cancels the active sign-in attempt on pluginID if attemptID
// matches (or if attemptID is empty). Detaching the VM (when not playing) is
// atomic under m.mu with RetainSession, and SignIn waits for teardown to finish
// before freeing the single-flight slot (zero TOCTOU / zero ABA).
func (m *Manager) CancelSignIn(pluginID, attemptID string) bool {
	m.mu.Lock()
	if attemptID != "" {
		// Record the cancellation under m.mu even if SignIn has not registered yet,
		// so a cancel landing in the Kotlin->JNI->Go handoff window prevents SignIn
		// from ever running or writing credentials.
		m.markCancelledAttemptLocked(pluginID, attemptID)
	}
	att := m.signIns[pluginID]
	if att == nil || (attemptID != "" && att.attemptID != attemptID) {
		m.mu.Unlock()
		return false
	}
	if att.cancelled.Swap(true) {
		// Already cancelling/cancelled; wait for completion if needed.
		doneCh := att.cancelDone
		m.mu.Unlock()
		if doneCh != nil {
			<-doneCh
		}
		return true
	}
	doneCh := make(chan struct{})
	att.cancelDone = doneCh
	targetAttempt := att.attemptID
	cancel := att.cancel
	p := m.plugins[pluginID]
	playing := m.playbackRefs[pluginID] > 0
	cancelWebCB := m.onCancelWebSignIn

	var closeVM func()
	if p != nil {
		if !playing {
			// Atomically detach VM under m.mu so RetainSession can never attach
			// playback to a VM that is about to be terminated.
			closeVM = p.DetachVMForCancel()
		} else {
			// Keep playing VM alive; freeze disk storage writes & schedule swap on idle.
			p.FreezeStorageForCancelledSignIn(targetAttempt)
			m.pendingSwap[pluginID] = true
		}
	}
	m.mu.Unlock()

	defer close(doneCh)
	cancel()
	if cancelWebCB != nil {
		go cancelWebCB(pluginID, targetAttempt)
	}
	if closeVM != nil {
		closeVM()
	} else if p != nil && playing {
		go p.TryCancelSignInExport()
	}
	return true
}
