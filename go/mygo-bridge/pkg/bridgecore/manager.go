// Package bridgecore provides the stateful, thread-safe Go plugin registry and
// JSON-RPC dispatch layer consumed by the Android c-shared C ABI bridge.
package bridgecore

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/AsukaMujica/mygo-bridge/pkg/i18n"
	"github.com/AsukaMujica/mygo-bridge/pkg/music"
	"github.com/AsukaMujica/mygo-bridge/pkg/plugin"
)

// ErrPluginBusy is returned when an operation that requires wiping persistent
// data (clean reset) or starting a duplicate sign-in cannot run while active.
var ErrPluginBusy = errors.New("plugin is currently active; stop playback before resetting plugin data")

// ErrNotFound reports that no loaded plugin exists for the requested ID.
var ErrNotFound = errors.New("plugin not found")

// Envelope is the uniform JSON wire response returned across the C ABI boundary.
type Envelope struct {
	OK    bool   `json:"ok"`
	Data  any    `json:"data,omitempty"`
	Code  string `json:"code,omitempty"`
	Error string `json:"error,omitempty"`
}

// PluginSnapshot describes a loaded plugin for Kotlin / Asuka UI consumption.
type PluginSnapshot struct {
	ID          string             `json:"id"`
	Info        music.Info         `json:"info"`
	Exports     []string           `json:"exports"`
	Permissions plugin.Permissions `json:"permissions"`
	Granted     bool               `json:"granted"`
	Origin      *plugin.Origin     `json:"origin,omitempty"`
	Icon        string             `json:"icon,omitempty"`
	Dir         string             `json:"dir"`
	PendingSwap bool               `json:"pendingSwap,omitempty"`
	DataReset   bool               `json:"dataReset,omitempty"`
}

// PendingSnapshot describes a downloaded/verified plugin waiting for confirmation.
type PendingSnapshot struct {
	PendingID             string             `json:"pendingId"`
	ID                    string             `json:"id"`
	Name                  string             `json:"name"`
	Version               string             `json:"version"`
	Repo                  string             `json:"repo,omitempty"`
	Path                  string             `json:"path,omitempty"`
	Permissions           plugin.Permissions `json:"permissions"`
	AsksForMore           bool               `json:"asksForMore,omitempty"`
	OriginConflict        bool               `json:"originConflict,omitempty"`
	LocalUpdate           bool               `json:"localUpdate,omitempty"`
	AlreadyInstalledOther bool               `json:"alreadyInstalledOther,omitempty"`
	PreviousRepo          string             `json:"previousRepo,omitempty"`
}

// SignInResult describes the completed outcome of an attempt-scoped signIn call.
type SignInResult struct {
	AttemptID      string         `json:"attemptId"`
	Account        *music.Account `json:"account,omitempty"`
	StorageMutated bool           `json:"storageMutated"`
}

type signInAttempt struct {
	attemptID  string
	cancel     context.CancelFunc
	cancelled  atomic.Bool
	cancelDone chan struct{}
}

// UpdateCheckResult describes the latest upstream status for an installed plugin.
type UpdateCheckResult struct {
	PluginID         string `json:"pluginId"`
	Repo             string `json:"repo"`
	InstalledVersion string `json:"installedVersion"`
	LatestVersion    string `json:"latestVersion"`
	HasUpdate        bool   `json:"hasUpdate"`
}

// Manager coordinates loaded plugins, staged pending installs, active playback
// session locks (for deferred hot-swap), and host callbacks.
type Manager struct {
	initMu              sync.Mutex
	mu                  sync.RWMutex
	coldSwept           bool
	pluginsDir          string
	dataDir             string
	plugins             map[string]*plugin.Plugin
	fingerprints        map[string]string
	pending             map[string]*plugin.Pending
	playbackRefs        map[string]int            // plugins actively playing audio
	signIns             map[string]*signInAttempt // single-flight active sign-in attempt per plugin
	cancelledAttempts   map[string]struct{}       // tombstones for CancelSignIn arriving before SignIn registers
	cancelledOrder      []string                  // bounded FIFO for cancelledAttempts
	pendingSwap         map[string]bool           // reload deferred until playbackRefs == 0 && signIns == nil
	reloading           map[string]chan struct{}  // in-flight reload barrier so getPlugin waits instead of returning notFound
	inFlight            map[string]int            // active JS-entering calls per plugin (blocks concurrent TrimMemory close)
	vmWarm              map[string]bool           // plugins whose JS VM may have been started since last close/reload
	lastUsed            map[string]int64          // UnixNano of last JS call start/finish per plugin (idle eviction threshold)
	closing             map[string]chan struct{}  // in-flight background VM close barrier so Call waits until Close finishes
	lastTrimNano        atomic.Int64              // UnixNano of last runtime.GC + FreeOSMemory (throttle guard)
	idleEvictAfter      time.Duration             // non-aggressive TrimMemory idle age threshold (0 => default 2m)
	signInPrompt        func(pluginID string, prompt music.SignInPrompt)
	signInPromptAttempt func(pluginID, attemptID string, prompt music.SignInPrompt)
	onCancelWebSignIn   func(pluginID, attemptID string)
	onReloaded          func(pluginID string, snap PluginSnapshot)

	opMuGuard sync.Mutex
	opMus     map[string]*sync.Mutex
}

// NewManager creates an uninitialized Manager. Call Init before loading plugins.
func NewManager() *Manager {
	return &Manager{
		plugins:           map[string]*plugin.Plugin{},
		fingerprints:      map[string]string{},
		pending:           map[string]*plugin.Pending{},
		playbackRefs:      map[string]int{},
		signIns:           map[string]*signInAttempt{},
		cancelledAttempts: map[string]struct{}{},
		pendingSwap:       map[string]bool{},
		reloading:         map[string]chan struct{}{},
		inFlight:          map[string]int{},
		vmWarm:            map[string]bool{},
		lastUsed:          map[string]int64{},
		closing:           map[string]chan struct{}{},
		opMus:             map[string]*sync.Mutex{},
	}
}

func (m *Manager) isActiveLocked(pluginID string) bool {
	return m.playbackRefs[pluginID] > 0 || m.signIns[pluginID] != nil
}

func (m *Manager) opLock(pluginID string) *sync.Mutex {
	m.opMuGuard.Lock()
	defer m.opMuGuard.Unlock()
	mu := m.opMus[pluginID]
	if mu == nil {
		mu = &sync.Mutex{}
		m.opMus[pluginID] = mu
	}
	return mu
}

// Init configures paths, protocol version, language, and mobile memory cap,
// and cleans up any leftover .installing-* directories from prior crashes.
func (m *Manager) Init(pluginsDir, dataDir, appVersion, lang string, memoryLimitBytes int64) error {
	if pluginsDir == "" || dataDir == "" {
		return errors.New("pluginsDir and dataDir are required")
	}
	if err := os.MkdirAll(pluginsDir, 0o755); err != nil {
		return err
	}
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return err
	}
	m.initMu.Lock()
	defer m.initMu.Unlock()

	m.mu.Lock()
	doColdSweep := !m.coldSwept && len(m.plugins) == 0 && len(m.pending) == 0
	if doColdSweep {
		m.coldSwept = true
	}
	m.pluginsDir = pluginsDir
	m.dataDir = dataDir
	m.mu.Unlock()

	if doColdSweep {
		plugin.SweepColdStart(pluginsDir)
	}
	plugin.SetCatalogCacheDir(filepath.Join(dataDir, "_catalog"))
	plugin.SetAppVersion(appVersion)
	i18n.SetLanguage(lang)
	if memoryLimitBytes <= 0 {
		memoryLimitBytes = 64 << 20 // 64 MiB mobile default
	}
	plugin.SetMemoryLimit(memoryLimitBytes)
	return nil
}

// SetSignInPromptHandler registers a host callback invoked when a plugin emits host.signInPrompt.
func (m *Manager) SetSignInPromptHandler(fn func(pluginID string, prompt music.SignInPrompt)) {
	m.mu.Lock()
	m.signInPrompt = fn
	for id, p := range m.plugins {
		m.attachHooksLocked(id, p)
	}
	m.mu.Unlock()
}

// SetSignInPromptAttemptHandler registers an attempt-aware host callback for host.signInPrompt.
func (m *Manager) SetSignInPromptAttemptHandler(fn func(pluginID, attemptID string, prompt music.SignInPrompt)) {
	m.mu.Lock()
	m.signInPromptAttempt = fn
	for id, p := range m.plugins {
		m.attachHooksLocked(id, p)
	}
	m.mu.Unlock()
}

// SetCancelWebSignInHandler registers a host callback invoked when an active
// sign-in attempt is cancelled so the host can dismiss any open WebView window.
func (m *Manager) SetCancelWebSignInHandler(fn func(pluginID, attemptID string)) {
	m.mu.Lock()
	m.onCancelWebSignIn = fn
	m.mu.Unlock()
}

// SetReloadedHandler registers an optional callback notified when a deferred reload activates.
func (m *Manager) SetReloadedHandler(fn func(pluginID string, snap PluginSnapshot)) {
	m.mu.Lock()
	m.onReloaded = fn
	m.mu.Unlock()
}

func (m *Manager) attachHooksLocked(id string, p *plugin.Plugin) {
	fnAttempt := m.signInPromptAttempt
	fnLegacy := m.signInPrompt
	if fnAttempt == nil && fnLegacy == nil {
		p.OnSignInPrompt(nil)
		p.OnSignInPromptAttempt(nil)
	} else {
		p.OnSignInPromptAttempt(func(attemptID string, prompt music.SignInPrompt) {
			// Gate stale prompts strictly: attempt-mode NEVER emits empty attemptId
			// or prompts from cancelled / superseded attempts.
			m.mu.RLock()
			att := m.signIns[id]
			drop := false
			if fnAttempt != nil {
				drop = attemptID == "" || att == nil || att.attemptID != attemptID || att.cancelled.Load()
			} else if attemptID != "" {
				drop = att == nil || att.attemptID != attemptID || att.cancelled.Load()
			} else if att != nil && att.cancelled.Load() {
				drop = true
			}
			m.mu.RUnlock()
			if drop {
				return
			}
			if fnAttempt != nil {
				fnAttempt(id, attemptID, prompt)
			} else if fnLegacy != nil {
				fnLegacy(id, prompt)
			}
		})
	}
}

// Discover incrementally reconciles pluginsDir against currently loaded plugins.
// Unchanged plugins keep their running VMs untouched so UI refreshes or Activity
// recreations never interrupt active background playback. Changed plugins that
// are actively playing are marked pendingSwap instead of killed mid-track.
// Discover never touches .installing-* staging folders or in-flight installs.
func (m *Manager) Discover() ([]PluginSnapshot, error) {
	m.mu.RLock()
	pluginsDir, dataDir := m.pluginsDir, m.dataDir
	m.mu.RUnlock()
	if pluginsDir == "" {
		return nil, errors.New("bridge not initialized")
	}

	onDisk, err := plugin.DiscoverPluginDirs(pluginsDir)
	if err != nil {
		return nil, err
	}

	seenIDs := map[string]bool{}
	for idHint, dir := range onDisk {
		fp := plugin.DirFingerprint(dir)
		// Fast path: already-loaded plugin occupies this exact dir with same fingerprint.
		m.mu.RLock()
		matchedID := ""
		for id, existing := range m.plugins {
			if existing.Dir() == dir {
				matchedID = id
				break
			}
		}
		same := matchedID != "" && m.fingerprints[matchedID] == fp && !m.pendingSwap[matchedID]
		m.mu.RUnlock()
		if same {
			seenIDs[matchedID] = true
			continue
		}

		// Determine plugin ID safely (usually matches directory/pointer key).
		id := idHint
		if !plugin.ValidPluginID(id) {
			probe, err := plugin.Load(dir, dataDir)
			if err != nil {
				continue
			}
			id = probe.Manifest().ID
			probe.Retire()
		}
		seenIDs[id] = true

		opMu := m.opLock(id)
		opMu.Lock()
		// Re-verify authoritative active directory under opLock(id) so concurrent
		// installs or removals are never overwritten with stale snapshots.
		curDir, ok := plugin.ResolvePluginDir(pluginsDir, id)
		if !ok {
			opMu.Unlock()
			continue
		}
		curFP := plugin.DirFingerprint(curDir)
		m.mu.RLock()
		curExisting := m.plugins[id]
		alreadyCurrent := curExisting != nil && curExisting.Dir() == curDir && m.fingerprints[id] == curFP && !m.pendingSwap[id]
		busy := curExisting != nil && m.isActiveLocked(id)
		m.mu.RUnlock()
		if alreadyCurrent {
			opMu.Unlock()
			continue
		}
		if busy {
			m.mu.Lock()
			m.pendingSwap[id] = true
			m.mu.Unlock()
			opMu.Unlock()
			continue
		}
		_, _ = m.reloadPluginOpLocked(id, false, false, true)
		opMu.Unlock()
	}

	// Retire any plugin whose directory was removed from disk (re-verified under opLock).
	m.mu.RLock()
	var staleIDs []string
	for id := range m.plugins {
		if !seenIDs[id] {
			staleIDs = append(staleIDs, id)
		}
	}
	m.mu.RUnlock()

	for _, id := range staleIDs {
		opMu := m.opLock(id)
		opMu.Lock()
		if _, stillOnDisk := plugin.ResolvePluginDir(pluginsDir, id); stillOnDisk {
			opMu.Unlock()
			continue
		}
		m.mu.Lock()
		old := m.plugins[id]
		if old != nil && !m.isActiveLocked(id) {
			delete(m.plugins, id)
			delete(m.fingerprints, id)
			delete(m.pendingSwap, id)
		} else {
			old = nil
		}
		m.mu.Unlock()
		if old != nil {
			old.Retire()
		}
		opMu.Unlock()
	}

	return m.ListPlugins(), nil
}

// ListPlugins returns snapshots of currently loaded plugins sorted by ID.
func (m *Manager) ListPlugins() []PluginSnapshot {
	m.mu.RLock()
	defer m.mu.RUnlock()
	return m.listSnapshotsLocked()
}

func (m *Manager) listSnapshotsLocked() []PluginSnapshot {
	ids := make([]string, 0, len(m.plugins))
	for id := range m.plugins {
		ids = append(ids, id)
	}
	slices.Sort(ids)
	out := make([]PluginSnapshot, 0, len(ids))
	for _, id := range ids {
		out = append(out, m.snapshotOfLocked(id, m.plugins[id], false))
	}
	return out
}

func (m *Manager) snapshotOfLocked(id string, p *plugin.Plugin, dataReset bool) PluginSnapshot {
	return PluginSnapshot{
		ID:          id,
		Info:        p.Info(),
		Exports:     p.Exports(),
		Permissions: p.Permissions(),
		Granted:     p.Granted(),
		Origin:      p.Origin(),
		Icon:        p.Icon(),
		Dir:         p.Dir(),
		PendingSwap: m.pendingSwap[id],
		DataReset:   dataReset,
	}
}

func (m *Manager) getPlugin(id string) (*plugin.Plugin, error) {
	for {
		m.mu.RLock()
		p := m.plugins[id]
		waitCh := m.reloading[id]
		m.mu.RUnlock()
		if p != nil {
			return p, nil
		}
		if waitCh != nil {
			<-waitCh
			continue
		}
		return nil, fmt.Errorf("%w: %s", ErrNotFound, id)
	}
}

func newPendingID() string {
	var b [12]byte
	_, _ = rand.Read(b[:])
	return strings.ToLower(hex.EncodeToString(b[:]))
}
