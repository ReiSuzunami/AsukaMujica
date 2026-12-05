package bridgecore

import (
	"errors"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/AsukaMujica/mygo-bridge/pkg/music"
	"github.com/AsukaMujica/mygo-bridge/pkg/plugin"
)

func TestImmutableVersionedHotSwapDuringPlayback(t *testing.T) {
	pluginsDir := t.TempDir()
	dataDir := t.TempDir()

	m := NewManager()
	t.Cleanup(m.CloseAll)
	if err := m.Init(pluginsDir, dataDir, "0.1.25", "zh-CN", 64<<20); err != nil {
		t.Fatal(err)
	}

	// Install local v1 with a plugin-local marker file and persisted storage.
	src := t.TempDir()
	_ = os.WriteFile(filepath.Join(src, "plugin.json"), []byte(`{"id":"swap-p","version":"1.0.0"}`), 0o644)
	_ = os.WriteFile(filepath.Join(src, "index.js"), []byte(`
export function suggest() {
  host.storage.set("tok", "KEPT_TOKEN");
  return ["v1:" + host.dir];
}`), 0o644)
	pd1, err := m.OpenLocal(src)
	if err != nil {
		t.Fatal(err)
	}
	snap1, err := m.ConfirmInstallWithMode(pd1.PendingID, plugin.DataModeDefault)
	if err != nil {
		t.Fatal(err)
	}
	v1Dir := snap1.Dir
	r1, err := m.Call("swap-p", "suggest", nil)
	if err != nil || r1.([]string)[0] != "v1:"+v1Dir {
		t.Fatalf("v1 suggest: %#v %v", r1, err)
	}

	// Retain active playback session, then install v2 with DataModeKeepLocal.
	m.RetainSession("swap-p")
	_ = os.WriteFile(filepath.Join(src, "plugin.json"), []byte(`{"id":"swap-p","version":"2.0.0"}`), 0o644)
	_ = os.WriteFile(filepath.Join(src, "index.js"), []byte(`
export function suggest() {
  return ["v2:" + host.dir + ":" + String(host.storage.get("tok") || "")];
}`), 0o644)
	pd2, err := m.OpenLocal(src)
	if err != nil {
		t.Fatal(err)
	}
	if !pd2.LocalUpdate || pd2.OriginConflict {
		t.Fatalf("expected LocalUpdate=true & OriginConflict=false (distinct classifications), got %+v", pd2)
	}
	// Default mode MUST reject so UI asks user keep vs reset.
	if _, err := m.ConfirmInstallWithMode(pd2.PendingID, plugin.DataModeDefault); ErrorCode(err) != "originConflict" {
		t.Fatalf("expected originConflict in default mode, got %v", err)
	}

	var reloadedSnap atomic.Pointer[PluginSnapshot]
	m.SetReloadedHandler(func(id string, snap PluginSnapshot) {
		if id == "swap-p" {
			cp := snap
			reloadedSnap.Store(&cp)
		}
	})

	// KeepLocal during active playback defers VM swap while flipping pointer to immutable v2 dir.
	snapPending, err := m.ConfirmInstallWithMode(pd2.PendingID, plugin.DataModeKeepLocal)
	if err != nil {
		t.Fatal(err)
	}
	if !snapPending.PendingSwap || snapPending.Dir != v1Dir {
		t.Fatalf("expected deferred swap still serving v1Dir %q, got %+v", v1Dir, snapPending)
	}

	// Old VM STILL runs v1 and its v1Dir is completely untouched on disk.
	rStillV1, err := m.Call("swap-p", "suggest", nil)
	if err != nil || rStillV1.([]string)[0] != "v1:"+v1Dir {
		t.Fatalf("old VM did not stay on immutable v1 dir: %#v %v", rStillV1, err)
	}
	v2ActiveDir, ok := plugin.ResolvePluginDir(pluginsDir, "swap-p")
	if !ok || v2ActiveDir == v1Dir {
		t.Fatalf("active pointer should already point to distinct v2 dir: v1=%q v2=%q", v1Dir, v2ActiveDir)
	}

	// Release playback -> deferred reload activates v2, preserves KEPT_TOKEN, and deletes old v1Dir.
	if err := m.ReleaseSession("swap-p"); err != nil {
		t.Fatal(err)
	}
	if rs := reloadedSnap.Load(); rs == nil || rs.Dir != v2ActiveDir || rs.PendingSwap {
		t.Fatalf("expected onReloaded with v2ActiveDir %q, got %+v", v2ActiveDir, rs)
	}
	r2, err := m.Call("swap-p", "suggest", nil)
	if err != nil || r2.([]string)[0] != "v2:"+v2ActiveDir+":KEPT_TOKEN" {
		t.Fatalf("expected v2 with preserved token, got %#v %v", r2, err)
	}
	if _, err := os.Stat(v1Dir); !os.IsNotExist(err) {
		t.Fatalf("expected old v1Dir %q to be deleted after swap", v1Dir)
	}

	// Uninstall -> local data remains with local lock -> reinstalling local lets the user
	// choose KeepLocal (preserves KEPT_TOKEN) OR CleanReset (wipes KEPT_TOKEN).
	if err := m.RemovePlugin("swap-p"); err != nil {
		t.Fatal(err)
	}
	pd3, err := m.OpenLocal(src)
	if err != nil {
		t.Fatal(err)
	}
	if !pd3.LocalUpdate || pd3.OriginConflict {
		t.Fatalf("post-uninstall local install must have LocalUpdate=true & OriginConflict=false, got %+v", pd3)
	}
	if _, err := m.ConfirmInstallWithMode(pd3.PendingID, plugin.DataModeDefault); ErrorCode(err) != "originConflict" {
		t.Fatalf("post-uninstall DataModeDefault must still ask for explicit choice, got %v", err)
	}
	snapKeep, err := m.ConfirmInstallWithMode(pd3.PendingID, plugin.DataModeKeepLocal)
	if err != nil || snapKeep.DataReset {
		t.Fatalf("expected post-uninstall DataModeKeepLocal to succeed without reset, got %+v %v", snapKeep, err)
	}
	rKeep, err := m.Call("swap-p", "suggest", nil)
	if err != nil || rKeep.([]string)[0] != "v2:"+snapKeep.Dir+":KEPT_TOKEN" {
		t.Fatalf("expected KEPT_TOKEN preserved on local reinstall KeepLocal, got %#v %v", rKeep, err)
	}

	// Uninstall again and verify CleanReset wipes KEPT_TOKEN cleanly.
	if err := m.RemovePlugin("swap-p"); err != nil {
		t.Fatal(err)
	}
	pd4, err := m.OpenLocal(src)
	if err != nil {
		t.Fatal(err)
	}
	snapReset, err := m.ConfirmInstallWithMode(pd4.PendingID, plugin.DataModeCleanReset)
	if err != nil || !snapReset.DataReset {
		t.Fatalf("expected clean reset install after uninstall, got %+v %v", snapReset, err)
	}
	r3, err := m.Call("swap-p", "suggest", nil)
	if err != nil || r3.([]string)[0] != "v2:"+snapReset.Dir+":" {
		t.Fatalf("expected wiped storage after clean reset, got %#v %v", r3, err)
	}

	// Cross-origin 1-step Replace & Reset: mark currently installed plugin as owned by alice/repo-a,
	// store a secret, then stage a local plugin with the same ID. Default & KeepLocal MUST fail
	// with alreadyInstalled (requeueing pending), while CleanReset succeeds in 1 step & wipes old data.
	if err := os.WriteFile(filepath.Join(dataDir, "swap-p", "storage.json"), []byte(`{"tok":"SECRET_A"}`), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(snapReset.Dir, ".origin.json"), []byte(`{"repo":"alice/repo-a","version":"1.0.0"}`), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := plugin.WriteOriginLock(dataDir, "swap-p", "alice/repo-a"); err != nil {
		t.Fatal(err)
	}
	pdReplace, err := m.OpenLocal(src)
	if err != nil {
		t.Fatal(err)
	}
	if !pdReplace.AlreadyInstalledOther || pdReplace.PreviousRepo != "alice/repo-a" {
		t.Fatalf("expected AlreadyInstalledOther=true PreviousRepo=alice/repo-a, got %+v", pdReplace)
	}
	if _, err := m.ConfirmInstallWithMode(pdReplace.PendingID, plugin.DataModeDefault); ErrorCode(err) != "alreadyInstalled" {
		t.Fatalf("expected alreadyInstalled on DataModeDefault, got %v", err)
	}
	if _, err := m.ConfirmInstallWithMode(pdReplace.PendingID, plugin.DataModeKeepLocal); ErrorCode(err) != "alreadyInstalled" {
		t.Fatalf("expected alreadyInstalled on DataModeKeepLocal, got %v", err)
	}
	snapReplaced, err := m.ConfirmInstallWithMode(pdReplace.PendingID, plugin.DataModeCleanReset)
	if err != nil || !snapReplaced.DataReset {
		t.Fatalf("expected 1-step Replace & Reset to succeed, got %+v %v", snapReplaced, err)
	}
	rRep, err := m.Call("swap-p", "suggest", nil)
	if err != nil || rRep.([]string)[0] != "v2:"+snapReplaced.Dir+":" {
		t.Fatalf("expected wiped data after Replace & Reset, got %#v %v", rRep, err)
	}
	if ptr, ok := plugin.ReadActivePointer(pluginsDir, "swap-p"); !ok || ptr.PrevDir != "" {
		t.Fatalf("expected PrevDir cleared on cross-origin replace, got %+v (ok=%v)", ptr, ok)
	}
}

func TestSignInSingleFlightCancelNoABAAndPlaybackSafety(t *testing.T) {
	pluginsDir := t.TempDir()
	dataDir := t.TempDir()

	m := NewManager()
	t.Cleanup(m.CloseAll)
	if err := m.Init(pluginsDir, dataDir, "0.1.25", "zh-CN", 64<<20); err != nil {
		t.Fatal(err)
	}

	// Plugin with an uninterruptible QR polling loop that tries to write storage on tick 2.
	src := t.TempDir()
	_ = os.WriteFile(filepath.Join(src, "plugin.json"), []byte(`{"id":"qr-p","version":"1.0.0"}`), 0o644)
	_ = os.WriteFile(filepath.Join(src, "index.js"), []byte(`
let seq = 0;
export async function signIn() {
  const my = ++seq;
  host.signInPrompt({ qr: "https://example.com/qr/" + my, text: "scan " + my });
  await new Promise((r) => setTimeout(r, 400));
  host.storage.set("leaked", "from-" + my);
  return { id: "u" + my, name: "user" + my };
}
export function suggest() {
  return [String(host.storage.get("leaked") || "clean")];
}`), 0o644)

	pd, err := m.OpenLocal(src)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := m.ConfirmInstallWithMode(pd.PendingID, plugin.DataModeDefault); err != nil {
		t.Fatal(err)
	}

	var promptMu sync.Mutex
	var prompts []string
	promptReady := make(chan struct{}, 4)
	m.SetSignInPromptAttemptHandler(func(pluginID, attemptID string, prompt music.SignInPrompt) {
		promptMu.Lock()
		prompts = append(prompts, attemptID+":"+prompt.QR)
		promptMu.Unlock()
		select {
		case promptReady <- struct{}{}:
		default:
		}
	})

	// 1. Start attemptA, verify single-flight rejects concurrent attempt, then cancel attemptA.
	type signInOut struct {
		res *SignInResult
		err error
	}
	outA := make(chan signInOut, 1)
	go func() {
		r, err := m.SignIn("qr-p", "attempt-A")
		outA <- signInOut{r, err}
	}()
	select {
	case <-promptReady:
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for attempt-A prompt")
	}

	// Concurrent signIn must fail with busy.
	if _, err := m.SignIn("qr-p", "attempt-dup"); ErrorCode(err) != "busy" {
		t.Fatalf("expected busy on concurrent signIn, got %v", err)
	}

	// Cancel with wrong attemptID must be a no-op.
	if m.CancelSignIn("qr-p", "wrong-attempt") {
		t.Fatal("CancelSignIn accepted mismatched attemptId")
	}
	// Cancel attempt-A while idle -> must wake immediately, block late storage write!
	if !m.CancelSignIn("qr-p", "attempt-A") {
		t.Fatal("CancelSignIn(attempt-A) returned false")
	}
	select {
	case a := <-outA:
		if !errors.Is(a.err, plugin.ErrCancelled) || ErrorCode(a.err) != "cancelled" {
			t.Fatalf("expected ErrCancelled for attempt-A, got %v", a.err)
		}
		if a.res == nil || a.res.StorageMutated {
			t.Fatalf("expected cancelled attempt-A StorageMutated=false, got %+v", a.res)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("attempt-A did not cancel promptly")
	}

	// Wait past attempt-A's 400ms timer to prove late storage write never happened.
	time.Sleep(500 * time.Millisecond)
	if res, err := m.Call("qr-p", "suggest", nil); err != nil || res.([]string)[0] != "clean" {
		t.Fatalf("expected clean storage after cancelled attempt-A, got %#v (%v)", res, err)
	}

	// 2. Immediately start attempt-B and ensure stale CancelSignIn(attempt-A) cannot touch it (no ABA).
	resB := make(chan *SignInResult, 1)
	errB := make(chan error, 1)
	go func() {
		r, err := m.SignIn("qr-p", "attempt-B")
		resB <- r
		errB <- err
	}()
	select {
	case <-promptReady:
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for attempt-B prompt")
	}
	if m.CancelSignIn("qr-p", "attempt-A") {
		t.Fatal("stale CancelSignIn(attempt-A) cancelled attempt-B (ABA bug)")
	}
	if err := <-errB; err != nil {
		t.Fatalf("attempt-B failed: %v", err)
	}
	gotB := <-resB
	if gotB == nil || gotB.AttemptID != "attempt-B" || !gotB.StorageMutated || gotB.Account == nil {
		t.Fatalf("unexpected attempt-B result: %+v", gotB)
	}
}

func TestWebSignInHostCancelMapsDeterministicallyToCancelled(t *testing.T) {
	pluginsDir := t.TempDir()
	dataDir := t.TempDir()

	m := NewManager()
	t.Cleanup(m.CloseAll)
	if err := m.Init(pluginsDir, dataDir, "0.1.25", "zh-CN", 64<<20); err != nil {
		t.Fatal(err)
	}

	src := t.TempDir()
	_ = os.WriteFile(filepath.Join(src, "plugin.json"), []byte(`{"id":"web-p","permissions":{"network":["music.163.com"]}}`), 0o644)
	// Plugin deliberately wraps any webSignIn error into a generic Error (simulating real community plugins).
	_ = os.WriteFile(filepath.Join(src, "index.js"), []byte(`
export async function signIn() {
  try {
    const r = await host.webSignIn({ url: "https://music.163.com/#/login", cookiesOf: "https://music.163.com/", until: ["MUSIC_U"] });
    return { id: r.cookie, name: "ok" };
  } catch (e) {
    throw new Error("wrapped: " + e.message);
  }
}`), 0o644)

	pd, err := m.OpenLocal(src)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := m.ConfirmInstallWithMode(pd.PendingID, plugin.DataModeDefault); err != nil {
		t.Fatal(err)
	}

	var gotAttempt string
	plugin.SetWebSignIn(func(o plugin.WebSignIn) (string, error) {
		gotAttempt = o.AttemptID
		return "", plugin.ErrCancelled
	})
	t.Cleanup(func() { plugin.SetWebSignIn(nil) })

	_, err = m.SignIn("web-p", "web-att-1")
	if gotAttempt != "web-att-1" {
		t.Fatalf("expected WebSignIn.AttemptID 'web-att-1', got %q", gotAttempt)
	}
	if !errors.Is(err, plugin.ErrCancelled) || ErrorCode(err) != "cancelled" {
		t.Fatalf("expected deterministic ErrCancelled even when JS wrapped error, got %v (%s)", err, ErrorCode(err))
	}
}

func TestCancelSignInDoesNotKillActivePlaybackVM(t *testing.T) {
	pluginsDir := t.TempDir()
	dataDir := t.TempDir()

	m := NewManager()
	t.Cleanup(m.CloseAll)
	if err := m.Init(pluginsDir, dataDir, "0.1.25", "zh-CN", 64<<20); err != nil {
		t.Fatal(err)
	}

	src := t.TempDir()
	_ = os.WriteFile(filepath.Join(src, "plugin.json"), []byte(`{"id":"play-p","version":"1.0.0"}`), 0o644)
	_ = os.WriteFile(filepath.Join(src, "index.js"), []byte(`
let bootId = Math.random().toString(36).slice(2);
let cancelled = false;
export function cancelSignIn() { cancelled = true; }
export async function signIn() {
  cancelled = false;
  host.signInPrompt({ qr: "https://example.com/qr", text: "scan" });
  for (let i = 0; i < 50 && !cancelled; i++) {
    await new Promise((r) => setTimeout(r, 20));
  }
  if (cancelled) throw new Error("cancelled by user");
  return { id: "u1", name: "u1" };
}
export function suggest() { return [bootId]; }`), 0o644)

	pd, err := m.OpenLocal(src)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := m.ConfirmInstallWithMode(pd.PendingID, plugin.DataModeDefault); err != nil {
		t.Fatal(err)
	}

	rBefore, err := m.Call("play-p", "suggest", nil)
	if err != nil {
		t.Fatal(err)
	}
	bootBefore := rBefore.([]string)[0]

	// Retain playback, start signIn, then cancel signIn -> VM bootId MUST remain unchanged during playback!
	m.RetainSession("play-p")
	prompted := make(chan struct{}, 1)
	m.SetSignInPromptAttemptHandler(func(pluginID, attemptID string, _ music.SignInPrompt) {
		select {
		case prompted <- struct{}{}:
		default:
		}
	})
	errCh := make(chan error, 1)
	go func() {
		_, err := m.SignIn("play-p", "play-att-1")
		errCh <- err
	}()
	select {
	case <-prompted:
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for prompt")
	}

	if !m.CancelSignIn("play-p", "play-att-1") {
		t.Fatal("CancelSignIn returned false")
	}
	if err := <-errCh; !errors.Is(err, plugin.ErrCancelled) {
		t.Fatalf("expected ErrCancelled, got %v", err)
	}

	rDuring, err := m.Call("play-p", "suggest", nil)
	if err != nil || rDuring.([]string)[0] != bootBefore {
		t.Fatalf("active playback VM was disrupted! before=%q during=%#v err=%v", bootBefore, rDuring, err)
	}

	// Releasing playback triggers deferred clean reload (new bootId).
	if err := m.ReleaseSession("play-p"); err != nil {
		t.Fatal(err)
	}
	rAfter, err := m.Call("play-p", "suggest", nil)
	if err != nil || rAfter.([]string)[0] == bootBefore {
		t.Fatalf("expected fresh VM after playback release, got %#v (%v)", rAfter, err)
	}
}
