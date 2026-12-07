package bridgecore

import (
	"context"
	"fmt"

	"github.com/AsukaMujica/mygo-bridge/pkg/plugin"
)

// RetainSession increments active playback refcount so hot updates defer
// retiring the running VM until ReleaseSession drops active usage to zero.
func (m *Manager) RetainSession(pluginID string) {
	m.mu.Lock()
	m.playbackRefs[pluginID]++
	m.mu.Unlock()
}

// ReleaseSession decrements active playback refcount and applies any deferred
// hot reload once the plugin has no active playback or sign-in attempt.
func (m *Manager) ReleaseSession(pluginID string) error {
	m.mu.Lock()
	if m.playbackRefs[pluginID] > 0 {
		m.playbackRefs[pluginID]--
	}
	shouldReload := !m.isActiveLocked(pluginID) && m.pendingSwap[pluginID]
	m.mu.Unlock()
	if !shouldReload {
		return nil
	}
	return m.applyDeferredReload(pluginID)
}

func (m *Manager) applyDeferredReload(pluginID string) error {
	if !plugin.ValidPluginID(pluginID) {
		return fmt.Errorf("invalid plugin id: %q", pluginID)
	}
	opMu := m.opLock(pluginID)
	opMu.Lock()
	snap, err := m.reloadPluginOpLocked(pluginID, false, true, false)
	opMu.Unlock()
	if err != nil {
		// Keep pendingSwap[pluginID] = true so next idle transition retries.
		return err
	}
	if snap == nil {
		// Another session retained the plugin before opLock was acquired.
		return nil
	}
	m.mu.RLock()
	cb := m.onReloaded
	m.mu.RUnlock()
	if cb != nil {
		cb(pluginID, *snap)
	}
	return nil
}

// ReloadPlugin validates pluginID, refuses if a sign-in is active, pre-validates
// the target directory before retiring the old Plugin instance, and swaps in the
// fresh instance without exposing a transient plugin-not-found window.
func (m *Manager) ReloadPlugin(pluginID string) (*PluginSnapshot, error) {
	if !plugin.ValidPluginID(pluginID) {
		return nil, fmt.Errorf("invalid plugin id: %q", pluginID)
	}
	opMu := m.opLock(pluginID)
	opMu.Lock()
	defer opMu.Unlock()
	m.mu.RLock()
	signingIn := m.signIns[pluginID] != nil
	m.mu.RUnlock()
	if signingIn {
		return nil, fmt.Errorf("%w: sign-in in progress for %s", ErrPluginBusy, pluginID)
	}
	return m.reloadPluginOpLocked(pluginID, false, false, false)
}

func (m *Manager) reloadPluginOpLocked(pluginID string, dataReset bool, onlyIfIdle bool, deferIfBusy bool) (*PluginSnapshot, error) {
	m.mu.RLock()
	pluginsDir, dataDir := m.pluginsDir, m.dataDir
	if onlyIfIdle && (m.isActiveLocked(pluginID) || !m.pendingSwap[pluginID]) {
		m.mu.RUnlock()
		return nil, nil
	}
	m.mu.RUnlock()

	dir, ok := plugin.ResolvePluginDir(pluginsDir, pluginID)
	if !ok {
		return nil, fmt.Errorf("%w: %s", ErrNotFound, pluginID)
	}

	// Pre-validate candidate BEFORE detaching or retiring the running instance so
	// a broken/truncated version never leaves the registry empty. If PrevDir is
	// available, roll back and immediately retry loading PrevDir in the same call.
	probe, err := plugin.Load(dir, dataDir)
	if err != nil {
		if ptr, hasPtr := plugin.ReadActivePointer(pluginsDir, pluginID); hasPtr && ptr.PrevDir != "" {
			rolled := plugin.ActivePointer{ID: pluginID, Dir: ptr.PrevDir, Repo: ptr.Repo, Version: ptr.Version}
			if wErr := plugin.WriteActivePointer(pluginsDir, rolled); wErr == nil {
				if prevDir, prevOK := plugin.ResolvePluginDir(pluginsDir, pluginID); prevOK {
					if prevProbe, pErr := plugin.Load(prevDir, dataDir); pErr == nil {
						dir = prevDir
						probe = prevProbe
						err = nil
					}
				}
			}
		}
		if err != nil {
			return nil, err
		}
	}
	if probe.Manifest().ID != pluginID {
		probe.Retire()
		return nil, fmt.Errorf("manifest id %q does not match directory id %q", probe.Manifest().ID, pluginID)
	}
	probe.Retire()

	// Atomically re-check active usage under m.mu before detaching old, and
	// install reload barrier so concurrent getPlugin() waits instead of notFound.
	reloadCh := make(chan struct{})
	m.mu.Lock()
	if onlyIfIdle && (m.isActiveLocked(pluginID) || !m.pendingSwap[pluginID]) {
		m.mu.Unlock()
		return nil, nil
	}
	if deferIfBusy && m.isActiveLocked(pluginID) && m.plugins[pluginID] != nil {
		m.pendingSwap[pluginID] = true
		snap := m.snapshotOfLocked(pluginID, m.plugins[pluginID], false)
		m.mu.Unlock()
		return &snap, nil
	}
	old := m.plugins[pluginID]
	delete(m.plugins, pluginID)
	m.reloading[pluginID] = reloadCh
	m.mu.Unlock()

	defer func() {
		m.mu.Lock()
		if m.reloading[pluginID] == reloadCh {
			delete(m.reloading, pluginID)
		}
		m.mu.Unlock()
		close(reloadCh)
	}()

	// Synchronously retire old VM BEFORE loading fresh storage.json / settings.json.
	if old != nil {
		old.Retire()
	}

	fresh, err := plugin.Load(dir, dataDir)
	if err != nil {
		// Best-effort recovery from old directory if fresh unexpectedly failed.
		if old != nil {
			if restored, rErr := plugin.Load(old.Dir(), dataDir); rErr == nil {
				m.mu.Lock()
				m.attachHooksLocked(pluginID, restored)
				m.plugins[pluginID] = restored
				m.mu.Unlock()
			}
		}
		return nil, err
	}
	fp := plugin.DirFingerprint(dir)

	m.mu.Lock()
	m.attachHooksLocked(pluginID, fresh)
	m.plugins[pluginID] = fresh
	m.fingerprints[pluginID] = fp
	delete(m.pendingSwap, pluginID)
	delete(m.vmWarm, pluginID)
	snap := m.snapshotOfLocked(pluginID, fresh, dataReset)
	m.mu.Unlock()

	plugin.ClearPointerPrevDir(pluginsDir, pluginID)
	plugin.SweepPluginVersions(pluginsDir, pluginID, fresh.Dir())
	return &snap, nil
}

// ClosePlugin shuts down a plugin's running VM without retiring or removing it.
func (m *Manager) ClosePlugin(pluginID string) {
	m.mu.Lock()
	p := m.plugins[pluginID]
	delete(m.vmWarm, pluginID)
	m.mu.Unlock()
	if p != nil {
		p.Close()
	}
}

// CloseAll permanently retires all plugin VMs, cancels active sign-ins (notifying
// any open WebView sign-in windows), stops background workers, and discards staged installs.
func (m *Manager) CloseAll() {
	type cancelledSignIn struct {
		pluginID  string
		attemptID string
		cancel    context.CancelFunc
	}
	m.mu.Lock()
	plugins := make([]*plugin.Plugin, 0, len(m.plugins))
	for _, p := range m.plugins {
		plugins = append(plugins, p)
	}
	pendings := make([]*plugin.Pending, 0, len(m.pending))
	for _, pd := range m.pending {
		pendings = append(pendings, pd)
	}
	cancelled := make([]cancelledSignIn, 0, len(m.signIns))
	for id, att := range m.signIns {
		att.cancelled.Store(true)
		cancelled = append(cancelled, cancelledSignIn{id, att.attemptID, att.cancel})
	}
	cancelWebCB := m.onCancelWebSignIn
	m.plugins = map[string]*plugin.Plugin{}
	m.fingerprints = map[string]string{}
	m.pending = map[string]*plugin.Pending{}
	m.playbackRefs = map[string]int{}
	m.signIns = map[string]*signInAttempt{}
	m.cancelledAttempts = map[string]struct{}{}
	m.cancelledOrder = nil
	m.pendingSwap = map[string]bool{}
	m.vmWarm = map[string]bool{}
	m.mu.Unlock()

	for _, c := range cancelled {
		c.cancel()
		if cancelWebCB != nil {
			go cancelWebCB(c.pluginID, c.attemptID)
		}
	}
	for _, p := range plugins {
		p.Retire()
	}
	for _, pd := range pendings {
		pd.Discard()
	}
}

// RemovePlugin stops, retires, and deletes the plugin's active pointer and all
// versioned/legacy code folders while preserving origin-locked plugin-data/<id>.
func (m *Manager) RemovePlugin(pluginID string) error {
	if !plugin.ValidPluginID(pluginID) {
		return fmt.Errorf("invalid plugin id: %q", pluginID)
	}
	opMu := m.opLock(pluginID)
	opMu.Lock()
	defer opMu.Unlock()

	m.mu.Lock()
	pluginsDir := m.pluginsDir
	p := m.plugins[pluginID]
	att := m.signIns[pluginID]
	cancelWebCB := m.onCancelWebSignIn
	delete(m.plugins, pluginID)
	delete(m.fingerprints, pluginID)
	delete(m.pendingSwap, pluginID)
	delete(m.signIns, pluginID)
	delete(m.vmWarm, pluginID)
	m.mu.Unlock()
	if att != nil {
		att.cancelled.Store(true)
		att.cancel()
		if cancelWebCB != nil {
			go cancelWebCB(pluginID, att.attemptID)
		}
	}
	if p != nil {
		p.Retire()
		return plugin.RemovePluginVersions(pluginsDir, pluginID)
	}
	// Even if a broken plugin failed to load into m.plugins, allow uninstalling
	// its on-disk pointer/version dirs so the user is never deadlocked.
	if _, onDisk := plugin.ResolvePluginDir(pluginsDir, pluginID); onDisk {
		return plugin.RemovePluginVersions(pluginsDir, pluginID)
	}
	return fmt.Errorf("%w: %s", ErrNotFound, pluginID)
}
