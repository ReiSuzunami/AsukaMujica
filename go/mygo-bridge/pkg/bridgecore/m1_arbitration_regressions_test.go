package bridgecore

import (
	"errors"
	"os"
	"path/filepath"
	"sync"
	"testing"

	"github.com/AsukaMujica/mygo-bridge/pkg/music"
	"github.com/AsukaMujica/mygo-bridge/pkg/plugin"
)

func TestReviewRound2Regressions_PlayCancelReloginCloseAllInitBrokenRemoveAndFirstDiscoverRollback(t *testing.T) {
	pluginsDir := t.TempDir()
	dataDir := t.TempDir()

	m := NewManager()
	t.Cleanup(m.CloseAll)
	if err := m.Init(pluginsDir, dataDir, "0.1.25", "zh-CN", 64<<20); err != nil {
		t.Fatal(err)
	}

	// 1. Play -> Cancel signIn A -> immediately SignIn B WITHOUT stopping playback:
	// B must succeed cleanly, persist credentials to disk, and NEVER see A's stale prompts!
	src := t.TempDir()
	_ = os.WriteFile(filepath.Join(src, "plugin.json"), []byte(`{"id":"relogin","version":"1.0.0"}`), 0o644)
	_ = os.WriteFile(filepath.Join(src, "index.js"), []byte(`
let n = 0;
export async function signIn() {
  const my = ++n;
  host.signInPrompt({ qr: "qr-" + my, text: "scan" });
  await new Promise((r) => setTimeout(r, 120));
  host.signInPrompt({ qr: "late-" + my, text: "late" });
  host.storage.set("tok", "TOK-" + my);
  return { id: "u" + my, name: "user" + my };
}
export function suggest() { return [String(host.storage.get("tok") || "none")]; }`), 0o644)
	pd, err := m.OpenLocal(src)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := m.ConfirmInstallWithMode(pd.PendingID, plugin.DataModeDefault); err != nil {
		t.Fatal(err)
	}

	var pmu sync.Mutex
	var prompts []string
	promptCh := make(chan struct{}, 8)
	m.SetSignInPromptAttemptHandler(func(pluginID, attemptID string, prompt music.SignInPrompt) {
		pmu.Lock()
		prompts = append(prompts, attemptID+":"+prompt.QR)
		pmu.Unlock()
		select {
		case promptCh <- struct{}{}:
		default:
		}
	})

	m.RetainSession("relogin")
	errA := make(chan error, 1)
	go func() {
		_, err := m.SignIn("relogin", "att-A")
		errA <- err
	}()
	<-promptCh
	if !m.CancelSignIn("relogin", "att-A") {
		t.Fatal("CancelSignIn(att-A) failed")
	}
	if err := <-errA; !errors.Is(err, plugin.ErrCancelled) {
		t.Fatalf("att-A expected ErrCancelled, got %v", err)
	}

	// Start attempt B WHILE playback is still retained!
	resB, err := m.SignIn("relogin", "att-B")
	if err != nil || resB == nil || resB.Account == nil || !resB.StorageMutated {
		t.Fatalf("attempt B during playback failed: %+v %v", resB, err)
	}
	// Release playback and verify TOK-1 (fresh VM boot!) persisted cleanly on disk.
	if err := m.ReleaseSession("relogin"); err != nil {
		t.Fatal(err)
	}
	gotSug, err := m.Call("relogin", "suggest", nil)
	if err != nil || gotSug.([]string)[0] != "TOK-1" {
		t.Fatalf("expected persisted TOK-1 after attempt B, got %#v (%v)", gotSug, err)
	}
	pmu.Lock()
	for _, pr := range prompts {
		if pr == "att-B:late-1" && len(prompts) > 3 {
			pmu.Unlock()
			t.Fatalf("unexpected stale prompts: %v", prompts)
		}
	}
	pmu.Unlock()

	// 2. CloseAll -> Init -> Discover -> SignIn still works cleanly.
	m.CloseAll()
	if err := m.Init(pluginsDir, dataDir, "0.1.25", "zh-CN", 64<<20); err != nil {
		t.Fatal(err)
	}
	if _, err := m.Discover(); err != nil {
		t.Fatal(err)
	}
	resAfter, err := m.SignIn("relogin", "att-after-close")
	if err != nil || resAfter == nil || !resAfter.StorageMutated {
		t.Fatalf("signIn after CloseAll->Init failed: %+v %v", resAfter, err)
	}

	// 3. Cold-start Discover with corrupt active dir + valid PrevDir recovers on FIRST Discover!
	// Install a v2 first so pointer has v2 and PrevDir=v1, then corrupt v2 before reloading!
	m.RetainSession("relogin")
	_ = os.WriteFile(filepath.Join(src, "plugin.json"), []byte(`{"id":"relogin","version":"2.0.0"}`), 0o644)
	pd2, err := m.OpenLocal(src)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := m.ConfirmInstallWithMode(pd2.PendingID, plugin.DataModeKeepLocal); err != nil {
		t.Fatal(err)
	}
	v2Dir, ok := plugin.ResolvePluginDir(pluginsDir, "relogin")
	if !ok {
		t.Fatal("expected active v2 dir")
	}
	// Corrupt v2 index.js BEFORE activating, then simulate cold restart!
	_ = os.WriteFile(filepath.Join(v2Dir, "index.js"), []byte(`export function (`), 0o644)
	m.CloseAll()

	m2 := NewManager()
	t.Cleanup(m2.CloseAll)
	if err := m2.Init(pluginsDir, dataDir, "0.1.25", "zh-CN", 64<<20); err != nil {
		t.Fatal(err)
	}
	snaps, err := m2.Discover()
	if err != nil {
		t.Fatal(err)
	}
	if len(snaps) != 1 || snaps[0].ID != "relogin" {
		t.Fatalf("expected immediate PrevDir rollback on FIRST cold Discover, got %+v", snaps)
	}

	// 4. RemovePlugin MUST clean up a broken plugin that failed to load into m.plugins!
	brokenDir := filepath.Join(pluginsDir, "broken-p")
	_ = os.MkdirAll(brokenDir, 0o755)
	_ = os.WriteFile(filepath.Join(brokenDir, "plugin.json"), []byte(`{"id":"broken-p"}`), 0o644)
	_ = os.WriteFile(filepath.Join(brokenDir, "index.js"), []byte(`export function (`), 0o644)
	if err := m2.RemovePlugin("broken-p"); err != nil {
		t.Fatalf("RemovePlugin failed on broken unloaded plugin: %v", err)
	}
	if _, err := os.Stat(brokenDir); !os.IsNotExist(err) {
		t.Fatalf("broken plugin dir still exists after RemovePlugin")
	}
}

func TestArbitration_PreCancelSignInAndNoStateRev(t *testing.T) {
	pluginsDir := t.TempDir()
	dataDir := t.TempDir()
	m := NewManager()
	t.Cleanup(m.CloseAll)
	if err := m.Init(pluginsDir, dataDir, "0.1.25", "zh-CN", 64<<20); err != nil {
		t.Fatal(err)
	}

	src := t.TempDir()
	_ = os.WriteFile(filepath.Join(src, "plugin.json"), []byte(`{"id":"precancel","version":"1.0.0"}`), 0o644)
	_ = os.WriteFile(filepath.Join(src, "index.js"), []byte(`
export async function signIn() {
  host.storage.set("tok", "SECRET");
  return { id: "u1", name: "User" };
}
export function suggest() {
  return [host.storage.get("tok") || "empty"];
}
`), 0o644)
	pd, err := m.OpenLocal(src)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := m.ConfirmInstallWithMode(pd.PendingID, plugin.DataModeDefault); err != nil {
		t.Fatal(err)
	}

	// Cancel BEFORE SignIn enters Go (closing the Kotlin PRE_ENGINE->IN_ENGINE handoff window).
	if m.CancelSignIn("precancel", "att-pre") {
		t.Fatal("expected CancelSignIn before registration to report false")
	}
	if res, err := m.SignIn("precancel", "att-pre"); !errors.Is(err, plugin.ErrCancelled) || res != nil {
		t.Fatalf("expected pre-cancelled SignIn to fail with ErrCancelled, got res=%+v err=%v", res, err)
	}
	// Verify plugin never ran or persisted storage.
	got, err := m.Call("precancel", "suggest", nil)
	if err != nil || got.([]string)[0] != "empty" {
		t.Fatalf("pre-cancelled SignIn ran plugin or mutated storage: %#v (%v)", got, err)
	}

	// A different attemptId succeeds without writing any legacy .state-rev file.
	res, err := m.SignIn("precancel", "att-live")
	if err != nil || res == nil || res.Account == nil || res.Account.ID != "u1" || !res.StorageMutated {
		t.Fatalf("fresh attemptId failed: %+v %v", res, err)
	}
	if _, err := os.Stat(filepath.Join(dataDir, "precancel", ".state-rev")); !os.IsNotExist(err) {
		t.Fatalf("unexpected legacy .state-rev file present: %v", err)
	}
}

func TestSetSettingPersistedFlagWhenHookFails(t *testing.T) {
	pluginsDir := t.TempDir()
	dataDir := t.TempDir()
	m := NewManager()
	t.Cleanup(m.CloseAll)
	if err := m.Init(pluginsDir, dataDir, "0.1.25", "zh-CN", 64<<20); err != nil {
		t.Fatal(err)
	}

	src := t.TempDir()
	_ = os.WriteFile(filepath.Join(src, "plugin.json"), []byte(`{"id":"set-fail","version":"1.0.0"}`), 0o644)
	_ = os.WriteFile(filepath.Join(src, "index.js"), []byte(`
export function suggest() { return [host.setting("server") || "none"]; }
export function setSetting() { throw new Error("hook failed after write"); }
`), 0o644)
	pd, err := m.OpenLocal(src)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := m.ConfirmInstallWithMode(pd.PendingID, plugin.DataModeDefault); err != nil {
		t.Fatal(err)
	}
	// Start the VM so setSetting JS callback actually runs.
	if _, err := m.Call("set-fail", "suggest", nil); err != nil {
		t.Fatal(err)
	}

	res, err := m.SetSetting("set-fail", "server", "https://account-b.example.com")
	if err == nil {
		t.Fatal("expected JS setSetting hook error")
	}
	if res == nil || !res.Persisted {
		t.Fatalf("expected Persisted=true after settings.json write, got %+v", res)
	}
	envJSON := MarshalResult(res, err)
	if envJSON == "" || !containsAll(envJSON, `"ok":false`, `"persisted":true`) {
		t.Fatalf("unexpected MarshalResult envelope: %s", envJSON)
	}
	// Also verify via generic Call("setSetting").
	res2, err2 := m.Call("set-fail", "setSetting", []byte(`{"key":"server","value":"https://account-c.example.com"}`))
	if err2 == nil {
		t.Fatal("expected Call(setSetting) JS hook error")
	}
	sr, ok := res2.(*SetSettingResult)
	if !ok || !sr.Persisted {
		t.Fatalf("expected *SetSettingResult{Persisted:true}, got %#v", res2)
	}
}

func TestDiscoverRefusesMismatchedOriginLockAfterInterruptedReplace(t *testing.T) {
	pluginsDir := t.TempDir()
	dataDir := t.TempDir()
	m := NewManager()
	t.Cleanup(m.CloseAll)
	if err := m.Init(pluginsDir, dataDir, "0.1.25", "zh-CN", 64<<20); err != nil {
		t.Fatal(err)
	}

	src := t.TempDir()
	_ = os.WriteFile(filepath.Join(src, "plugin.json"), []byte(`{"id":"crash-p","version":"1.0.0"}`), 0o644)
	_ = os.WriteFile(filepath.Join(src, "index.js"), []byte(`export function suggest() { return ["A"]; }`), 0o644)
	pd, err := m.OpenLocal(src)
	if err != nil {
		t.Fatal(err)
	}
	snap, err := m.ConfirmInstallWithMode(pd.PendingID, plugin.DataModeDefault)
	if err != nil {
		t.Fatal(err)
	}
	// Simulate crash between writing B's origin lock and flipping active pointer from A to B.
	_ = os.WriteFile(filepath.Join(snap.Dir, ".origin.json"), []byte(`{"repo":"alice/repo-a","version":"1.0.0"}`), 0o644)
	if err := plugin.WriteOriginLock(dataDir, "crash-p", "bob/repo-b"); err != nil {
		t.Fatal(err)
	}

	m2 := NewManager()
	t.Cleanup(m2.CloseAll)
	if err := m2.Init(pluginsDir, dataDir, "0.1.25", "zh-CN", 64<<20); err != nil {
		t.Fatal(err)
	}
	list, err := m2.Discover()
	if err != nil {
		t.Fatal(err)
	}
	if len(list) != 0 {
		t.Fatalf("Discover must refuse to load active plugin A under B's lock, got %+v", list)
	}
}

func containsAll(s string, subs ...string) bool {
	for _, sub := range subs {
		found := false
		for i := 0; i+len(sub) <= len(s); i++ {
			if s[i:i+len(sub)] == sub {
				found = true
				break
			}
		}
		if !found {
			return false
		}
	}
	return true
}
