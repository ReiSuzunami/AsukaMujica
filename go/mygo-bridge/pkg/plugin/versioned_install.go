package plugin

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// InstallCheck captures the single authoritative origin-lock classification of
// a staged Pending plugin against pluginsDir and dataDir.
type InstallCheck struct {
	WillReset             bool
	LocalUpdate           bool
	AlreadyInstalledOther bool
	PreviousRepo          string
}

// InspectInstallVersioned classifies p against the active plugin code and
// persistent dataDir/<id>/.origin-lock.json in a single check.
func (p *Pending) InspectInstallVersioned(pluginsDir, dataDir string) InstallCheck {
	id := p.Manifest.ID
	var out InstallCheck

	installedNow := false
	installedLocal := false
	if activeDir, ok := ResolvePluginDir(pluginsDir, id); ok {
		installedNow = true
		var was Origin
		readJSON(filepath.Join(activeDir, originFile), &was)
		if !strings.EqualFold(was.Repo, p.Repo) {
			out.AlreadyInstalledOther = true
			out.PreviousRepo = was.Repo
			return out
		}
		installedLocal = was.Repo == ""
	}
	if dataDir == "" {
		out.LocalUpdate = installedNow && installedLocal && p.Repo == ""
		return out
	}

	lockedRepo, hasLock := ReadOriginLock(dataDir, id)
	prevRepo, conflict := CheckDataOriginConflict(dataDir, id, p.Repo)
	out.PreviousRepo = prevRepo

	if conflict && installedNow && p.Repo != "" && !hasLock {
		// Upgrading an existing installed GitHub plugin that predated .origin-lock.json.
		return out
	}

	// LocalUpdate applies to local->local installs both when replacing an
	// already-installed local plugin AND when reinstalling a local plugin after
	// uninstall while its persisted local origin lock (repo=="") still exists.
	// A GitHub repo lock can NEVER be classified as LocalUpdate.
	if p.Repo == "" {
		if hasLock && lockedRepo == "" && ((installedNow && installedLocal) || dataDirHasState(filepath.Join(dataDir, id))) {
			out.LocalUpdate = true
		} else if installedNow && installedLocal && !hasLock && !conflict {
			out.LocalUpdate = true
		}
	}
	if hasLock && lockedRepo != "" && normalizeRepo(p.Repo) != lockedRepo {
		out.WillReset = true
		out.LocalUpdate = false
		if out.PreviousRepo == "" {
			out.PreviousRepo = lockedRepo
		}
		return out
	}
	out.WillReset = conflict
	return out
}

// PrepareVersionedDir moves the staged plugin into an immutable directory under
// plugins/.versions/<id>/<ts>-<rand> and syncs key metadata files WITHOUT
// flipping plugins/<id>.active.json yet. On failure nothing is mutated.
func (p *Pending) PrepareVersionedDir(pluginsDir string) (verName, verPath string, err error) {
	id := p.Manifest.ID
	if p.Repo != "" {
		b, mErr := json.Marshal(Origin{Repo: p.Repo, Version: p.Version})
		if mErr != nil {
			return "", "", mErr
		}
		originPath := filepath.Join(p.root, originFile)
		if wErr := os.WriteFile(originPath, b, 0o644); wErr != nil {
			return "", "", wErr
		}
		syncFileBestEffort(originPath)
	}
	syncFileBestEffort(filepath.Join(p.root, "plugin.json"))
	mainName := p.Manifest.Main
	if mainName == "" {
		mainName = "index.js"
	}
	if filepath.IsLocal(mainName) {
		syncFileBestEffort(filepath.Join(p.root, mainName))
	}

	container := versionContainerDir(pluginsDir, id)
	if err := os.MkdirAll(container, 0o755); err != nil {
		return "", "", err
	}
	verName = fmt.Sprintf("%d-%s", time.Now().UnixNano(), randHexBytes(4))
	verPath = filepath.Join(container, verName)
	if err := os.Rename(p.root, verPath); err != nil {
		return "", "", err
	}
	syncDirBestEffort(verPath)
	syncDirBestEffort(container)
	return verName, verPath, nil
}

// ActivateVersionedDir flips plugins/<id>.active.json atomically to verName
// (optionally recording prevDir for crash rollback on same-origin updates) and
// cleans up p.tmp.
func (p *Pending) ActivateVersionedDir(pluginsDir, verName string) error {
	return p.ActivateVersionedDirWithRollback(pluginsDir, verName, true)
}

// ActivateVersionedDirWithRollback flips plugins/<id>.active.json atomically.
// Pass recordPrev=false on cross-origin/clean-reset installs so crash recovery
// can never roll back to the previous origin's code.
func (p *Pending) ActivateVersionedDirWithRollback(pluginsDir, verName string, recordPrev bool) error {
	id := p.Manifest.ID
	prevDir := ""
	if recordPrev {
		if prevPtr, ok := ReadActivePointer(pluginsDir, id); ok && prevPtr.Dir != verName {
			prevDir = prevPtr.Dir
		}
	}
	ptr := ActivePointer{
		ID:      id,
		Dir:     verName,
		PrevDir: prevDir,
		Repo:    p.Repo,
		Version: p.Version,
	}
	if err := WriteActivePointer(pluginsDir, ptr); err != nil {
		return err
	}
	_ = os.RemoveAll(p.tmp)
	return nil
}

// InstallVersionedWithOriginLock installs p using immutable versioned
// directories while enforcing persistent origin-lock isolation.
func (p *Pending) InstallVersionedWithOriginLock(pluginsDir, dataDir string, mode InstallDataMode) (didReset bool, newDir string, err error) {
	check := p.InspectInstallVersioned(pluginsDir, dataDir)
	if check.AlreadyInstalledOther {
		if mode != DataModeCleanReset {
			return false, "", fmt.Errorf("%w: %s", ErrAlreadyInstalled, p.Manifest.ID)
		}
		didReset = true
	}
	if mode == DataModeKeepLocal && !check.LocalUpdate {
		return false, "", fmt.Errorf("%w: %s", ErrOriginConflict, p.Manifest.ID)
	}
	if !didReset && check.WillReset {
		switch mode {
		case DataModeCleanReset:
			didReset = true
		case DataModeKeepLocal:
			// Verified LocalUpdate above.
		default:
			return false, "", fmt.Errorf("%w: %s", ErrOriginConflict, p.Manifest.ID)
		}
	}
	verName, verPath, err := p.PrepareVersionedDir(pluginsDir)
	if err != nil {
		return false, "", err
	}
	if dataDir != "" {
		if didReset {
			if err := os.RemoveAll(filepath.Join(dataDir, p.Manifest.ID)); err != nil {
				_ = os.RemoveAll(verPath)
				return false, "", err
			}
		}
		if err := writeOriginLock(dataDir, p.Manifest.ID, p.Repo); err != nil {
			_ = os.RemoveAll(verPath)
			return didReset, "", err
		}
	}
	if err := p.ActivateVersionedDirWithRollback(pluginsDir, verName, !didReset); err != nil {
		_ = os.RemoveAll(verPath)
		return didReset, "", err
	}
	return didReset, verPath, nil
}
