package plugin

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
)

const (
	activePointerSuffix = ".active.json"
	versionsRootName    = ".versions"
)

// ErrAlreadyInstalled reports that a different source already owns this plugin ID
// and must be uninstalled before installing the incoming plugin.
var ErrAlreadyInstalled = errors.New("a plugin with this id is already installed from another source")

// InstallDataMode governs how InstallVersionedWithOriginLock handles existing
// persistent data when an origin conflict or local replacement is detected.
type InstallDataMode int

const (
	// DataModeDefault fails with ErrOriginConflict whenever existing state does
	// not match the incoming repository origin.
	DataModeDefault InstallDataMode = iota
	// DataModeCleanReset wipes plugin-data/<id> before installing the new origin.
	DataModeCleanReset
	// DataModeKeepLocal keeps plugin-data/<id> ONLY when installing a local
	// plugin onto existing local-locked (or currently installed local) data.
	DataModeKeepLocal
)

// ActivePointer is stored atomically at plugins/<id>.active.json and names the
// immutable version directory inside plugins/.versions/<id>/<dir>.
type ActivePointer struct {
	ID      string `json:"id"`
	Dir     string `json:"dir"`
	PrevDir string `json:"prevDir,omitempty"`
	Repo    string `json:"repo,omitempty"`
	Version string `json:"version,omitempty"`
}

func activePointerPath(pluginsDir, pluginID string) string {
	return filepath.Join(pluginsDir, pluginID+activePointerSuffix)
}

func versionContainerDir(pluginsDir, pluginID string) string {
	return filepath.Join(pluginsDir, versionsRootName, pluginID)
}

func isSafeSingleSegment(name string) bool {
	return name != "" &&
		name != "." &&
		name != ".." &&
		!strings.HasPrefix(name, ".") &&
		filepath.IsLocal(name) &&
		!strings.ContainsAny(name, `/\`)
}

func isRealRegularDir(path string) bool {
	info, err := os.Lstat(path)
	if err != nil {
		return false
	}
	return info.Mode()&os.ModeSymlink == 0 && info.IsDir()
}

func randHexBytes(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func resolvePointerTarget(pluginsDir, pluginID, verDir string) (string, bool) {
	if !ValidPluginID(pluginID) || !isSafeSingleSegment(verDir) {
		return "", false
	}
	versionsRoot := filepath.Join(pluginsDir, versionsRootName)
	if !isRealRegularDir(versionsRoot) {
		return "", false
	}
	container := filepath.Join(versionsRoot, pluginID)
	if !isRealRegularDir(container) {
		return "", false
	}
	full := filepath.Join(container, verDir)
	if !isRealRegularDir(full) {
		return "", false
	}
	manifestInfo, err := os.Lstat(filepath.Join(full, "plugin.json"))
	if err != nil || manifestInfo.Mode()&os.ModeSymlink != 0 || !manifestInfo.Mode().IsRegular() {
		return "", false
	}
	return full, true
}

// ReadActivePointer reads plugins/<id>.active.json and validates that its target
// directory is a non-symlink child strictly inside plugins/.versions/<id>/.
func ReadActivePointer(pluginsDir, pluginID string) (*ActivePointer, bool) {
	if !ValidPluginID(pluginID) {
		return nil, false
	}
	path := activePointerPath(pluginsDir, pluginID)
	info, err := os.Lstat(path)
	if err != nil || info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() {
		return nil, false
	}
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, false
	}
	var ptr ActivePointer
	if err := json.Unmarshal(b, &ptr); err != nil {
		return nil, false
	}
	if ptr.ID != pluginID {
		return nil, false
	}
	if _, ok := resolvePointerTarget(pluginsDir, pluginID, ptr.Dir); !ok {
		// Fall back to PrevDir if power loss truncated the newer directory.
		if ptr.PrevDir != "" {
			if _, okPrev := resolvePointerTarget(pluginsDir, pluginID, ptr.PrevDir); okPrev {
				ptr.Dir = ptr.PrevDir
				ptr.PrevDir = ""
				return &ptr, true
			}
		}
		return nil, false
	}
	return &ptr, true
}

// WriteActivePointer atomically writes plugins/<id>.active.json via exclusive
// temp file creation + fsync + atomic rename + best-effort parent dir fsync.
func WriteActivePointer(pluginsDir string, ptr ActivePointer) error {
	if !ValidPluginID(ptr.ID) {
		return fmt.Errorf("invalid plugin id: %q", ptr.ID)
	}
	if !isSafeSingleSegment(ptr.Dir) {
		return fmt.Errorf("invalid version directory: %q", ptr.Dir)
	}
	if ptr.PrevDir != "" && !isSafeSingleSegment(ptr.PrevDir) {
		ptr.PrevDir = ""
	}
	b, err := json.Marshal(ptr)
	if err != nil {
		return err
	}
	tmpPath := filepath.Join(pluginsDir, fmt.Sprintf(".active-%s-%s.tmp", ptr.ID, randHexBytes(6)))
	f, err := os.OpenFile(tmpPath, os.O_CREATE|os.O_WRONLY|os.O_EXCL, 0o644)
	if err != nil {
		return err
	}
	if _, err := f.Write(b); err != nil {
		_ = f.Close()
		_ = os.Remove(tmpPath)
		return err
	}
	if err := f.Sync(); err != nil {
		_ = f.Close()
		_ = os.Remove(tmpPath)
		return err
	}
	if err := f.Close(); err != nil {
		_ = os.Remove(tmpPath)
		return err
	}
	target := activePointerPath(pluginsDir, ptr.ID)
	if err := os.Rename(tmpPath, target); err != nil {
		_ = os.Remove(tmpPath)
		return err
	}
	syncDirBestEffort(pluginsDir)
	return nil
}

func syncDirBestEffort(dir string) {
	if d, err := os.Open(dir); err == nil {
		_ = d.Sync()
		_ = d.Close()
	}
}

func syncFileBestEffort(path string) {
	if f, err := os.Open(path); err == nil {
		_ = f.Sync()
		_ = f.Close()
	}
}

// ResolvePluginDir returns the active directory for pluginID (checking the
// atomic pointer first, then falling back to a legacy flat plugins/<id>/ folder).
func ResolvePluginDir(pluginsDir, pluginID string) (string, bool) {
	if !ValidPluginID(pluginID) {
		return "", false
	}
	if ptr, ok := ReadActivePointer(pluginsDir, pluginID); ok {
		if full, ok := resolvePointerTarget(pluginsDir, pluginID, ptr.Dir); ok {
			return full, true
		}
	}
	legacy := filepath.Join(pluginsDir, pluginID)
	if isRealRegularDir(legacy) {
		if info, err := os.Lstat(filepath.Join(legacy, "plugin.json")); err == nil && info.Mode().IsRegular() {
			return legacy, true
		}
	}
	return "", false
}

// DiscoverPluginDirs returns the map of active plugin directories under
// pluginsDir (supporting both atomic versioned pointers under .versions/<id>/
// and legacy flat folders plugins/<id>/).
func DiscoverPluginDirs(pluginsDir string) (map[string]string, error) {
	entries, err := os.ReadDir(pluginsDir)
	if err != nil {
		return nil, err
	}
	activeByID := map[string]string{}

	// 1. Resolve all valid *.active.json pointers first.
	for _, e := range entries {
		if e.IsDir() || !strings.HasSuffix(e.Name(), activePointerSuffix) {
			continue
		}
		id := strings.TrimSuffix(e.Name(), activePointerSuffix)
		if ptr, ok := ReadActivePointer(pluginsDir, id); ok {
			if full, ok := resolvePointerTarget(pluginsDir, id, ptr.Dir); ok {
				activeByID[id] = full
			}
		}
	}

	// 2. Include legacy flat plugin directories not superseded by an active pointer.
	for _, e := range entries {
		name := e.Name()
		if !e.IsDir() || strings.HasPrefix(name, ".") {
			continue
		}
		if _, already := activeByID[name]; already {
			continue
		}
		full := filepath.Join(pluginsDir, name)
		if !isRealRegularDir(full) {
			continue
		}
		if info, err := os.Lstat(filepath.Join(full, "plugin.json")); err == nil && info.Mode().IsRegular() {
			activeByID[name] = full
		}
	}
	return activeByID, nil
}

// SweepColdStart cleans leftover staging (.installing-*), incomplete pointer
// temps (.active-*.tmp), unreferenced version directories inside .versions/<id>/,
// and superseded legacy flat folders. Must ONLY be called once at cold startup
// before any staged installs or live VMs exist.
func SweepColdStart(pluginsDir string) {
	entries, err := os.ReadDir(pluginsDir)
	if err != nil {
		return
	}
	activeIDs := map[string]*ActivePointer{}
	for _, e := range entries {
		if e.IsDir() || !strings.HasSuffix(e.Name(), activePointerSuffix) {
			continue
		}
		id := strings.TrimSuffix(e.Name(), activePointerSuffix)
		if ptr, ok := ReadActivePointer(pluginsDir, id); ok {
			activeIDs[id] = ptr
		} else {
			_ = os.Remove(filepath.Join(pluginsDir, e.Name()))
		}
	}

	for _, e := range entries {
		name := e.Name()
		full := filepath.Join(pluginsDir, name)
		if strings.HasPrefix(name, ".installing-") || strings.HasPrefix(name, ".active-") {
			_ = os.RemoveAll(full)
			continue
		}
		if !e.IsDir() || strings.HasPrefix(name, ".") {
			continue
		}
		// Legacy flat directory superseded by an active versioned pointer.
		if _, hasPtr := activeIDs[name]; hasPtr {
			_ = os.RemoveAll(full)
		}
	}

	// Clean unreferenced version dirs under .versions/<id>/.
	versionsRoot := filepath.Join(pluginsDir, versionsRootName)
	idDirs, err := os.ReadDir(versionsRoot)
	if err != nil {
		return
	}
	for _, idEntry := range idDirs {
		if !idEntry.IsDir() {
			continue
		}
		id := idEntry.Name()
		ptr := activeIDs[id]
		container := filepath.Join(versionsRoot, id)
		if ptr == nil {
			_ = os.RemoveAll(container)
			continue
		}
		vers, err := os.ReadDir(container)
		if err != nil {
			continue
		}
		for _, v := range vers {
			vName := v.Name()
			if vName == ptr.Dir || (ptr.PrevDir != "" && vName == ptr.PrevDir) {
				continue
			}
			_ = os.RemoveAll(filepath.Join(container, vName))
		}
	}
}

// SweepPluginVersions cleans unreferenced version directories and any legacy
// flat directory for a single pluginID while preserving keepDir (e.g., an active
// VM dir or current pointer dir). Caller MUST hold opLock(pluginID).
func SweepPluginVersions(pluginsDir, pluginID, keepDir string) {
	if !ValidPluginID(pluginID) {
		return
	}
	ptr, hasPtr := ReadActivePointer(pluginsDir, pluginID)
	container := versionContainerDir(pluginsDir, pluginID)
	if vers, err := os.ReadDir(container); err == nil {
		for _, v := range vers {
			full := filepath.Join(container, v.Name())
			if full == keepDir {
				continue
			}
			if hasPtr && v.Name() == ptr.Dir {
				continue
			}
			_ = os.RemoveAll(full)
		}
	}
	if hasPtr {
		legacy := filepath.Join(pluginsDir, pluginID)
		if legacy != keepDir && isRealRegularDir(legacy) {
			_ = os.RemoveAll(legacy)
		}
	}
}

// ClearPointerPrevDir clears PrevDir on plugins/<id>.active.json once the new
// active version has been loaded and verified cleanly.
func ClearPointerPrevDir(pluginsDir, pluginID string) {
	ptr, ok := ReadActivePointer(pluginsDir, pluginID)
	if !ok || ptr.PrevDir == "" {
		return
	}
	ptr.PrevDir = ""
	_ = WriteActivePointer(pluginsDir, *ptr)
}

// RemovePluginVersions deletes the active pointer, plugins/.versions/<id>/, and
// any legacy flat plugins/<id>/ directory while preserving plugin-data/<id>.
func RemovePluginVersions(pluginsDir, pluginID string) error {
	if !ValidPluginID(pluginID) {
		return fmt.Errorf("invalid plugin id: %q", pluginID)
	}
	var firstErr error
	if err := os.Remove(activePointerPath(pluginsDir, pluginID)); err != nil && !errors.Is(err, os.ErrNotExist) {
		firstErr = err
	}
	if err := os.RemoveAll(versionContainerDir(pluginsDir, pluginID)); err != nil && firstErr == nil {
		firstErr = err
	}
	legacy := filepath.Join(pluginsDir, pluginID)
	if isRealRegularDir(legacy) {
		if err := os.RemoveAll(legacy); err != nil && firstErr == nil {
			firstErr = err
		}
	}
	return firstErr
}
