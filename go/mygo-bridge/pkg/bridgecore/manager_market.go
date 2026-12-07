package bridgecore

import (
	"fmt"
	"net/url"
	"os"
	"path/filepath"

	"github.com/AsukaMujica/mygo-bridge/pkg/plugin"
)

func (m *Manager) GetSetting(pluginID, key string) (string, error) {
	p, err := m.getPlugin(pluginID)
	if err != nil {
		return "", err
	}
	return p.Setting(key), nil
}

// SetSettingResult reports whether settings.json was written to disk before any
// optional JS setSetting callback executed.
type SetSettingResult struct {
	Persisted bool `json:"persisted"`
}

func (m *Manager) SetSetting(pluginID, key, value string) (*SetSettingResult, error) {
	p, release, err := m.acquirePlugin(pluginID)
	if err != nil {
		return &SetSettingResult{Persisted: false}, err
	}
	defer release()
	persisted, err := p.SetSettingWithStatus(key, value)
	return &SetSettingResult{Persisted: persisted}, err
}

func (m *Manager) GrantProcess(pluginID string, granted bool) error {
	p, err := m.getPlugin(pluginID)
	if err != nil {
		return err
	}
	return p.Grant(granted)
}

// HeadersFor resolves requestHeaders for image or audio requests for pluginID.
func (m *Manager) HeadersFor(pluginID, rawURL, kind string) (map[string]string, error) {
	p, release, err := m.acquirePlugin(pluginID)
	if err != nil {
		return nil, err
	}
	defer release()
	u, err := url.Parse(rawURL)
	if err != nil {
		return nil, err
	}
	return p.HeadersFor(u, kind), nil
}

// Community queries GitHub for plugins tagged mygo-music-plugin.
func (m *Manager) Community(query string, page int) (*plugin.CommunityPage, error) {
	return plugin.Community(query, page)
}

// RefreshCommunity forces a revalidation of the community catalog cache.
func (m *Manager) RefreshCommunity(query string, page int) (*plugin.CommunityPage, error) {
	return plugin.CommunityRefresh(query, page)
}

// CheckUpdate checks whether an installed GitHub plugin has a newer release/commit
// using the rate-limit-free 302 release / git info/refs path when unauthenticated.
func (m *Manager) CheckUpdate(pluginID string) (*UpdateCheckResult, error) {
	p, err := m.getPlugin(pluginID)
	if err != nil {
		return nil, err
	}
	o := p.Origin()
	if o == nil {
		return nil, fmt.Errorf("plugin %s has no GitHub origin", pluginID)
	}
	latestVer, err := plugin.CheckLatestVersionNoQuota(o.Repo)
	if err != nil {
		return nil, err
	}
	return &UpdateCheckResult{
		PluginID:         pluginID,
		Repo:             o.Repo,
		InstalledVersion: o.Version,
		LatestVersion:    latestVer,
		HasUpdate:        plugin.IsNewer(latestVer, o.Version),
	}, nil
}

// FetchRepo downloads, unpacks, and statically verifies a GitHub plugin into staging.
func (m *Manager) FetchRepo(rawRepo string) (*PendingSnapshot, error) {
	repo, err := plugin.ParseRepo(rawRepo)
	if err != nil {
		return nil, err
	}
	m.mu.RLock()
	pluginsDir := m.pluginsDir
	m.mu.RUnlock()

	pd, err := plugin.Fetch(repo, pluginsDir)
	if err != nil {
		return nil, err
	}
	return m.registerPending(pd), nil
}

// OpenLocal copies/unpacks and statically verifies a local folder or .zip into staging.
func (m *Manager) OpenLocal(path string) (*PendingSnapshot, error) {
	m.mu.RLock()
	pluginsDir := m.pluginsDir
	m.mu.RUnlock()

	pd, err := plugin.Open(path, pluginsDir)
	if err != nil {
		return nil, err
	}
	return m.registerPending(pd), nil
}

func (m *Manager) registerPending(pd *plugin.Pending) *PendingSnapshot {
	pid := newPendingID()
	id := pd.Manifest.ID

	m.mu.Lock()
	pluginsDir, dataDir := m.pluginsDir, m.dataDir
	existing := m.plugins[id]
	m.pending[pid] = pd
	m.mu.Unlock()

	asksMore := false
	if existing != nil {
		asksMore = plugin.AsksForMore(existing.Permissions(), pd.Manifest.Permissions)
	}
	check := pd.InspectInstallVersioned(pluginsDir, dataDir)

	return &PendingSnapshot{
		PendingID:             pid,
		ID:                    id,
		Name:                  pd.Manifest.Name,
		Version:               pd.Version,
		Repo:                  pd.Repo,
		Path:                  pd.Path,
		Permissions:           pd.Manifest.Permissions,
		AsksForMore:           asksMore,
		OriginConflict:        check.WillReset && !check.LocalUpdate,
		LocalUpdate:           check.LocalUpdate,
		AlreadyInstalledOther: check.AlreadyInstalledOther,
		PreviousRepo:          check.PreviousRepo,
	}
}

// ConfirmInstall atomically claims and installs a staged pending plugin using
// DataModeCleanReset when cleanResetOnConflict is true, or DataModeDefault when false.
func (m *Manager) ConfirmInstall(pendingID string, cleanResetOnConflict bool) (*PluginSnapshot, error) {
	mode := plugin.DataModeDefault
	if cleanResetOnConflict {
		mode = plugin.DataModeCleanReset
	}
	return m.ConfirmInstallWithMode(pendingID, mode)
}

// ConfirmInstallWithMode installs a staged pending plugin into an immutable
// versioned directory with atomic pointer activation and strict origin-lock
// isolation. Conflict classification runs once under opLock(id); preparing the
// new versioned directory completes BEFORE retiring any live VM or wiping data.
func (m *Manager) ConfirmInstallWithMode(pendingID string, mode plugin.InstallDataMode) (*PluginSnapshot, error) {
	// Atomically claim pendingID so concurrent double-clicks cannot race on p.tmp.
	m.mu.Lock()
	pd := m.pending[pendingID]
	if pd != nil {
		delete(m.pending, pendingID)
	}
	pluginsDir, dataDir := m.pluginsDir, m.dataDir
	m.mu.Unlock()
	if pd == nil {
		return nil, fmt.Errorf("%w: pending install %s", ErrNotFound, pendingID)
	}

	id := pd.Manifest.ID
	opMu := m.opLock(id)
	opMu.Lock()
	defer opMu.Unlock()

	requeue := func() {
		m.mu.Lock()
		m.pending[pendingID] = pd
		m.mu.Unlock()
	}

	// Single authoritative origin-lock classification under opLock(id).
	check := pd.InspectInstallVersioned(pluginsDir, dataDir)
	needsWipe := false
	if check.AlreadyInstalledOther {
		if mode != plugin.DataModeCleanReset {
			requeue()
			return nil, fmt.Errorf("%w: %s", plugin.ErrAlreadyInstalled, id)
		}
		needsWipe = true
	}
	if mode == plugin.DataModeKeepLocal && !check.LocalUpdate {
		requeue()
		return nil, fmt.Errorf("%w: %s", plugin.ErrOriginConflict, id)
	}
	if !needsWipe && check.WillReset {
		switch mode {
		case plugin.DataModeCleanReset:
			needsWipe = true
		case plugin.DataModeKeepLocal:
			// Verified check.LocalUpdate above (local->local update or reinstall).
		default:
			requeue()
			return nil, fmt.Errorf("%w: %s", plugin.ErrOriginConflict, id)
		}
	}

	m.mu.Lock()
	existing := m.plugins[id]
	busy := m.isActiveLocked(id) && existing != nil
	var oldPerms plugin.Permissions
	if existing != nil {
		oldPerms = existing.Permissions()
	}
	if needsWipe && busy {
		m.mu.Unlock()
		requeue()
		return nil, fmt.Errorf("%w: %s", ErrPluginBusy, id)
	}
	m.mu.Unlock()

	// Prepare immutable version directory BEFORE retiring the old VM or wiping
	// data, so any filesystem failure leaves the existing plugin 100% intact.
	verName, verPath, err := pd.PrepareVersionedDir(pluginsDir)
	if err != nil {
		pd.Discard()
		return nil, err
	}

	if needsWipe {
		m.mu.Lock()
		existing = m.plugins[id]
		if m.isActiveLocked(id) && existing != nil {
			m.mu.Unlock()
			_ = os.RemoveAll(verPath)
			pd.Discard()
			return nil, fmt.Errorf("%w: %s", ErrPluginBusy, id)
		}
		delete(m.plugins, id)
		m.mu.Unlock()

		// Synchronously retire old VM BEFORE wiping dataDir/<id>.
		if existing != nil {
			existing.Retire()
		}
		if dataDir != "" {
			if err := os.RemoveAll(filepath.Join(dataDir, id)); err != nil {
				_ = os.RemoveAll(verPath)
				pd.Discard()
				return nil, err
			}
		}
	} else if dataDir != "" {
		// Check permission expansion against loaded instance OR on-disk previous manifest
		// (covering updates run before Discover loaded existing into m.plugins).
		needRevoke := false
		if existing != nil {
			needRevoke = plugin.ProcessAsksForMore(oldPerms, pd.Manifest.Permissions)
		} else if prevDir, prevOK := plugin.ResolvePluginDir(pluginsDir, id); prevOK {
			if prevPlug, lErr := plugin.Load(prevDir, dataDir); lErr == nil {
				needRevoke = plugin.ProcessAsksForMore(prevPlug.Permissions(), pd.Manifest.Permissions)
				prevPlug.Retire()
			}
		}
		if needRevoke {
			if err := plugin.ResetProcessGrant(dataDir, id); err != nil {
				_ = os.RemoveAll(verPath)
				pd.Discard()
				return nil, fmt.Errorf("failed to revoke inherited process grant before update: %w", err)
			}
		}
	}

	if dataDir != "" {
		if err := plugin.WriteOriginLock(dataDir, id, pd.Repo); err != nil {
			_ = os.RemoveAll(verPath)
			pd.Discard()
			if needsWipe {
				return &PluginSnapshot{ID: id, DataReset: true}, err
			}
			return nil, err
		}
	}

	if err := pd.ActivateVersionedDirWithRollback(pluginsDir, verName, !needsWipe); err != nil {
		_ = os.RemoveAll(verPath)
		pd.Discard()
		if needsWipe {
			// Data was already wiped and lock belongs to the incoming origin;
			// never reload the previous origin's code under the new lock.
			return &PluginSnapshot{ID: id, DataReset: true}, err
		}
		return nil, err
	}

	// Atomically reload or defer inside reloadPluginOpLocked (zero race window
	// between checking activeRefs and detaching the live VM).
	snap, err := m.reloadPluginOpLocked(id, needsWipe, false, !needsWipe)
	if err != nil && needsWipe {
		return &PluginSnapshot{ID: id, DataReset: true}, err
	}
	return snap, err
}

// DiscardPending cancels and removes a staged pending plugin.
func (m *Manager) DiscardPending(pendingID string) {
	m.mu.Lock()
	pd := m.pending[pendingID]
	delete(m.pending, pendingID)
	m.mu.Unlock()
	if pd != nil {
		pd.Discard()
	}
}
