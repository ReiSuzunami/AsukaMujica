package plugin

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
)

// originLockFile is stored inside plugin-data/<id>/ alongside settings.json,
// storage.json, and granted.json so that uninstalling a plugin and later
// installing a different repository with the same plugin ID never inherits
// cookies, storage, or process grants from the previous source.
const originLockFile = ".origin-lock.json"

// ErrOriginConflict reports that persistent data for this plugin ID belongs to
// a different or unknown origin and requires explicit clean isolation before
// installing.
var ErrOriginConflict = errors.New("persistent plugin data belongs to a different source")

type originLock struct {
	Repo string `json:"repo"` // normalized lowercase owner/repo, or "" for local installs
}

type originLockRead struct {
	Repo *string `json:"repo"`
}

func normalizeRepo(repo string) string {
	return strings.ToLower(strings.TrimSpace(repo))
}

func dirOriginRepo(dir string) string {
	var o Origin
	readJSON(filepath.Join(dir, originFile), &o)
	return normalizeRepo(o.Repo)
}

func dataDirHasState(pluginDataDir string) bool {
	entries, err := os.ReadDir(pluginDataDir)
	if err != nil {
		return false
	}
	for _, e := range entries {
		if e.Name() != originLockFile {
			return true
		}
	}
	return false
}

// ReadOriginLock reads the persisted origin binding for pluginID in dataDir.
// exists is true ONLY when .origin-lock.json contains an explicit string "repo"
// field ("" for local installs, or "owner/repo"); malformed files or missing
// "repo" fields ({} / null) return ("", false).
func ReadOriginLock(dataDir, pluginID string) (repo string, exists bool) {
	b, err := os.ReadFile(filepath.Join(dataDir, pluginID, originLockFile))
	if err != nil {
		return "", false
	}
	var l originLockRead
	if err := json.Unmarshal(b, &l); err != nil || l.Repo == nil {
		return "", false
	}
	return normalizeRepo(*l.Repo), true
}

func writeOriginLock(dataDir, pluginID, repo string) error {
	dir := filepath.Join(dataDir, pluginID)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	b, err := json.Marshal(originLock{Repo: normalizeRepo(repo)})
	if err != nil {
		return err
	}
	path := filepath.Join(dir, originLockFile)
	if err := os.WriteFile(path+".part", b, 0o600); err != nil {
		return err
	}
	return os.Rename(path+".part", path)
}

// WriteOriginLock atomically writes dataDir/<id>/.origin-lock.json.
func WriteOriginLock(dataDir, pluginID, repo string) error {
	return writeOriginLock(dataDir, pluginID, repo)
}

// ResetProcessGrant atomically clears granted.json inside dataDir/<id>/
// (used when a plugin update expands its permissions.process list).
func ResetProcessGrant(dataDir, pluginID string) error {
	dir := filepath.Join(dataDir, pluginID)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	path := filepath.Join(dir, "granted.json")
	if err := os.WriteFile(path+".part", []byte("false"), 0o600); err != nil {
		return err
	}
	return os.Rename(path+".part", path)
}

// processGrantRecord binds a persisted process grant to the exact process
// permission list that the user approved, so granting an old VM during a
// deferred hot-update window can never carry over to a newer version that
// requests additional process permissions.
type processGrantRecord struct {
	Granted bool     `json:"granted"`
	Process []string `json:"process,omitempty"`
}

func readProcessGrant(path string, wants Programs) bool {
	b, err := os.ReadFile(path)
	if err != nil {
		return false
	}
	var legacy bool
	if err := json.Unmarshal(b, &legacy); err == nil {
		return legacy
	}
	var rec processGrantRecord
	if err := json.Unmarshal(b, &rec); err != nil || !rec.Granted {
		return false
	}
	return !ProcessAsksForMore(Permissions{Process: Programs(rec.Process)}, Permissions{Process: wants})
}

func encodeProcessGrant(on bool, allowed Programs) any {
	if !on {
		return false
	}
	cp := append([]string(nil), allowed...)
	return processGrantRecord{Granted: true, Process: cp}
}

// CheckDataOriginConflict reports whether installing a plugin from newRepo
// would collide with existing persistent data in dataDir/<id>/ owned by a
// different or unknown origin (e.g., after uninstalling source A and installing
// source B with the same plugin ID).
func CheckDataOriginConflict(dataDir, pluginID, newRepo string) (prevRepo string, conflict bool) {
	pluginDataDir := filepath.Join(dataDir, pluginID)
	if !dataDirHasState(pluginDataDir) {
		return "", false
	}
	lockedRepo, hasLock := ReadOriginLock(dataDir, pluginID)
	want := normalizeRepo(newRepo)
	if !hasLock {
		// Unowned legacy state: never silently hand it to a newly installed source.
		return "", true
	}
	if lockedRepo == "" && want == "" {
		// Local -> local replacement: unknown provenance, treat as conflict unless reset confirmed.
		return "", true
	}
	if lockedRepo != want {
		return lockedRepo, true
	}
	return lockedRepo, false
}

// WillCleanReset reports whether installing p into (dir, dataDir) would require
// wiping stale dataDir/<id> due to an origin conflict, and whether a different
// installed repository currently owns plugins/<id>.
func (p *Pending) WillCleanReset(dir, dataDir string) (willReset bool, alreadyInstalledOther bool) {
	if dataDir == "" {
		return false, false
	}
	id := p.Manifest.ID
	target := filepath.Join(dir, id)
	installedNow := false
	if _, err := os.Stat(target); err == nil {
		installedNow = true
		var was Origin
		readJSON(filepath.Join(target, originFile), &was)
		if !strings.EqualFold(was.Repo, p.Repo) {
			return false, true
		}
	}
	_, hasLock := ReadOriginLock(dataDir, id)
	_, conflict := CheckDataOriginConflict(dataDir, id, p.Repo)
	if conflict && installedNow && p.Repo != "" && !hasLock {
		return false, false
	}
	return conflict, false
}

// InstallWithOriginLock installs p into dir while enforcing persistent origin
// binding in dataDir/<id>/.origin-lock.json.
func (p *Pending) InstallWithOriginLock(dir, dataDir string, cleanResetOnConflict bool) error {
	_, err := p.InstallAtomicWithOriginLock(dir, dataDir, cleanResetOnConflict)
	return err
}

// InstallAtomicWithOriginLock enforces origin-lock isolation and returns
// didReset=true when stale persistent data was wiped before installing.
// Order on reset: wipe data -> write lock -> Install, eliminating the crash
// window where new code is installed without a lock on disk.
func (p *Pending) InstallAtomicWithOriginLock(dir, dataDir string, cleanResetOnConflict bool) (bool, error) {
	if dataDir == "" {
		return false, p.Install(dir)
	}
	id := p.Manifest.ID
	willReset, otherInstalled := p.WillCleanReset(dir, dataDir)
	if otherInstalled {
		return false, fmt.Errorf("a plugin called %s is already installed", id)
	}

	didReset := false
	if willReset {
		if !cleanResetOnConflict {
			return false, fmt.Errorf("%w: %s", ErrOriginConflict, id)
		}
		if err := os.RemoveAll(filepath.Join(dataDir, id)); err != nil {
			return false, err
		}
		didReset = true
	}

	// Write lock BEFORE placing plugin code so a crash mid-install can never
	// leave installed code with unowned data.
	if err := writeOriginLock(dataDir, id, p.Repo); err != nil {
		return didReset, err
	}
	if err := p.Install(dir); err != nil {
		return didReset, err
	}
	return didReset, nil
}
