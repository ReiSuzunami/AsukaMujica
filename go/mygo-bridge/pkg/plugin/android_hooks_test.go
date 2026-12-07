package plugin

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
)

type fakeSpawnProc struct {
	pid      int
	lines    chan string
	done     chan int
	killed   atomic.Bool
	mu       sync.Mutex
	written  string
	errOut   string
	closedIn bool
}

func (f *fakeSpawnProc) PID() int { return f.pid }
func (f *fakeSpawnProc) Write(text string) error {
	f.mu.Lock()
	f.written += text
	f.mu.Unlock()
	return nil
}
func (f *fakeSpawnProc) CloseStdin() error {
	f.mu.Lock()
	f.closedIn = true
	f.mu.Unlock()
	return nil
}
func (f *fakeSpawnProc) ReadLine() (string, bool) {
	l, ok := <-f.lines
	return l, ok
}
func (f *fakeSpawnProc) Wait() int { return <-f.done }
func (f *fakeSpawnProc) Kill() error {
	f.killed.Store(true)
	return nil
}
func (f *fakeSpawnProc) ErrorOutput() string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.errOut
}

func TestSpawnHandlerLifecycleAndPermissionErrors(t *testing.T) {
	t.Cleanup(func() { SetSpawnHandler(nil) })

	var lastProc *fakeSpawnProc
	SetSpawnHandler(func(pluginID, dir, command string, args []string) (SpawnProcess, error) {
		p := &fakeSpawnProc{
			pid:    4242,
			lines:  make(chan string, 2),
			done:   make(chan int, 1),
			errOut: "Input #0, matroska,webm\n",
		}
		p.lines <- "ok:" + command + ":" + strings.Join(args, ",")
		close(p.lines)
		p.done <- 0
		lastProc = p
		return p, nil
	})

	src := `
export async function suggest({ query }) {
  const proc = host.spawn("ffmpeg", ["-i", query]);
  proc.write("stdin-data");
  proc.closeStdin();
  const line = await proc.readLine();
  const code = await proc.wait();
  return [line, String(code), proc.errorOutput().trim()];
}`
	// Must still enforce grant error with exact "allowed" substring contract.
	p := load(t, `{"id":"yt","permissions":{"process":["ffmpeg"]}}`, src)
	if _, err := p.Suggest("track1"); err == nil || !strings.Contains(err.Error(), "allowed") {
		t.Fatalf("expected grant error containing 'allowed', got %v", err)
	}
	if err := p.Grant(true); err != nil {
		t.Fatal(err)
	}
	got, err := p.Suggest("track1")
	if err != nil {
		t.Fatalf("spawn with handler failed: %v", err)
	}
	if len(got) != 3 || got[0] != "ok:ffmpeg:-i,track1" || got[1] != "0" || !strings.Contains(got[2], "Input #0") {
		t.Fatalf("unexpected result: %#v", got)
	}
	if lastProc == nil || !lastProc.closedIn || lastProc.written != "stdin-data" {
		t.Fatalf("handler did not receive stdin lifecycle")
	}

	// Verify Close kills active custom spawn processes.
	hangProc := &fakeSpawnProc{pid: 9999, lines: make(chan string), done: make(chan int)}
	SetSpawnHandler(func(pluginID, dir, command string, args []string) (SpawnProcess, error) {
		return hangProc, nil
	})
	p2 := load(t, `{"id":"yt2","permissions":{"process":["ffmpeg"]}}`, `
export function suggest() {
  host.spawn("ffmpeg", ["-version"]);
  return ["started"];
}`)
	_ = p2.Grant(true)
	if _, err := p2.Suggest("x"); err != nil {
		t.Fatal(err)
	}
	p2.Close()
	if !hangProc.killed.Load() {
		t.Fatal("Close() did not kill custom SpawnProcess")
	}
}

func TestOriginLockPreventsUninstallReinstallCredentialLeak(t *testing.T) {
	pluginsDir := t.TempDir()
	dataDir := t.TempDir()

	makePending := func(repo, id, code string) *Pending {
		tmp := t.TempDir()
		root := filepath.Join(tmp, "root")
		if err := os.MkdirAll(root, 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(root, "plugin.json"), []byte(`{"id":"`+id+`","permissions":{"process":["ffmpeg"]}}`), 0o644); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(root, "index.js"), []byte(code), 0o644); err != nil {
			t.Fatal(err)
		}
		p, err := checked(root, tmp, repo, &Pending{Release: Release{Repo: repo, Version: "v1.0.0"}})
		if err != nil {
			t.Fatal(err)
		}
		return p
	}

	// 1. Install plugin "music-x" from alice/music-x, store secret cookie & grant process.
	pA := makePending("alice/music-x", "music-x", `
export function suggest({ query }) {
  if (query === "save") host.storage.set("cookie", "SECRET_ALICE_TOKEN");
  return [String(host.storage.get("cookie") || "")];
}`)
	if err := pA.InstallWithOriginLock(pluginsDir, dataDir, false); err != nil {
		t.Fatalf("install A: %v", err)
	}
	loadedA, err := Load(filepath.Join(pluginsDir, "music-x"), dataDir)
	if err != nil {
		t.Fatal(err)
	}
	if err := loadedA.Grant(true); err != nil {
		t.Fatal(err)
	}
	if _, err := loadedA.Suggest("save"); err != nil {
		t.Fatal(err)
	}
	// 2. Uninstall A (removes plugins/music-x, preserves plugin-data/music-x).
	if err := loadedA.Remove(nil); err != nil {
		t.Fatal(err)
	}

	// 3. Reinstall from SAME repo alice/music-x -> preserves cookie & grant!
	pA2 := makePending("Alice/Music-X", "music-x", `
export function suggest() { return [String(host.storage.get("cookie") || "")]; }`)
	if err := pA2.InstallWithOriginLock(pluginsDir, dataDir, false); err != nil {
		t.Fatalf("same-repo reinstall should succeed: %v", err)
	}
	loadedA2, err := Load(filepath.Join(pluginsDir, "music-x"), dataDir)
	if err != nil {
		t.Fatal(err)
	}
	gotSame, err := loadedA2.Suggest("")
	if err != nil || gotSame[0] != "SECRET_ALICE_TOKEN" || !loadedA2.Granted() {
		t.Fatalf("same-repo reinstall lost state: got=%v granted=%v err=%v", gotSame, loadedA2.Granted(), err)
	}
	_ = loadedA2.Remove(nil)

	// 4. Install SAME ID from DIFFERENT repo mallory/music-x:
	//    - without cleanResetOnConflict -> MUST fail with ErrOriginConflict
	//    - with cleanResetOnConflict -> MUST wipe Alice's cookie & process grant!
	pB := makePending("mallory/music-x", "music-x", `
export function suggest() { return [String(host.storage.get("cookie") || "")]; }`)
	err = pB.InstallWithOriginLock(pluginsDir, dataDir, false)
	if !errors.Is(err, ErrOriginConflict) {
		t.Fatalf("expected ErrOriginConflict for different repo after uninstall, got %v", err)
	}
	if err := pB.InstallWithOriginLock(pluginsDir, dataDir, true); err != nil {
		t.Fatalf("clean-reset install B failed: %v", err)
	}
	loadedB, err := Load(filepath.Join(pluginsDir, "music-x"), dataDir)
	if err != nil {
		t.Fatal(err)
	}
	defer loadedB.Close()
	gotB, err := loadedB.Suggest("")
	if err != nil {
		t.Fatal(err)
	}
	if gotB[0] != "" {
		t.Fatalf("SECURITY BREACH: Mallory inherited Alice's cookie: %q", gotB[0])
	}
	if loadedB.Granted() {
		t.Fatalf("SECURITY BREACH: Mallory inherited Alice's process grant")
	}
}

func TestLocalImportStripsForgedOriginFile(t *testing.T) {
	srcDir := t.TempDir()
	pluginsDir := t.TempDir()
	_ = os.WriteFile(filepath.Join(srcDir, "plugin.json"), []byte(`{"id":"spoof"}`), 0o644)
	_ = os.WriteFile(filepath.Join(srcDir, "index.js"), []byte(`export function suggest() { return ["ok"]; }`), 0o644)
	_ = os.WriteFile(filepath.Join(srcDir, originFile), []byte(`{"repo":"egoist/mygo-music-youtube-music","version":"v9.9.9"}`), 0o644)

	pending, err := Open(srcDir, pluginsDir)
	if err != nil {
		t.Fatal(err)
	}
	defer pending.Discard()
	if _, err := os.Stat(filepath.Join(pending.root, originFile)); !os.IsNotExist(err) {
		t.Fatalf("local import failed to strip forged %s", originFile)
	}
}

func TestPickAssetAndroid(t *testing.T) {
	names := []string{"plugin-darwin-arm64.zip", "plugin-linux-amd64.zip", "plugin-android-arm64.zip"}
	if got := pickAsset(names, "android", "arm64"); got != 2 {
		t.Fatalf("expected android asset index 2, got %d", got)
	}
	desktopOnly := []string{"plugin-darwin-arm64.zip", "plugin-windows-amd64.zip"}
	if got := pickAsset(desktopOnly, "android", "arm64"); got != -1 {
		t.Fatalf("desktop-only assets should return -1 on android, got %d", got)
	}
	withGeneric := []string{"plugin-darwin-arm64.zip", "plugin-bundle.zip"}
	if got := pickAsset(withGeneric, "android", "arm64"); got != 1 {
		t.Fatalf("expected generic zip index 1, got %d", got)
	}
}

func TestFlushIdleConnectionsSafe(t *testing.T) {
	FlushIdleConnections()
}
