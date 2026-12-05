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

func TestAll46MethodsDispatched(t *testing.T) {
	pluginsDir := t.TempDir()
	dataDir := t.TempDir()

	m := NewManager()
	t.Cleanup(m.CloseAll)
	if err := m.Init(pluginsDir, dataDir, "0.1.25", "zh-CN", 64<<20); err != nil {
		t.Fatal(err)
	}

	demoDir := filepath.Join("..", "..", "examples", "demo-plugin")
	pd, err := m.OpenLocal(demoDir)
	if err != nil {
		t.Fatal(err)
	}
	snap, err := m.ConfirmInstallWithMode(pd.PendingID, plugin.DataModeDefault)
	if err != nil {
		t.Fatal(err)
	}
	if len(snap.Exports) != 46 {
		t.Fatalf("expected 46 exports, got %d", len(snap.Exports))
	}

	// Invoke all 46 upstream methods in valid lifecycle order.
	cases := []struct {
		method string
		params string
	}{
		{"signIn", `{}`},
		{"account", `{}`},
		{"setSetting", `{"key":"greeting","value":"Hello"}`},
		{"home", `{}`},
		{"browse", `{"page":"discover"}`},
		{"search", `{"query":"Song","kind":"tracks","offset":0}`},
		{"suggest", `{"query":"S"}`},
		{"recent", `{}`},
		{"played", `{"id":"t1"}`},
		{"like", `{"id":"t1","on":true}`},
		{"isLiked", `{"ids":["t1","t2"]}`},
		{"liked", `{"offset":0}`},
		{"likeEpisode", `{"id":"e1","on":true}`},
		{"album", `{"id":"al1"}`},
		{"artist", `{"id":"a1"}`},
		{"saveAlbum", `{"id":"al1","on":true}`},
		{"savedAlbums", `{"offset":0}`},
		{"followArtist", `{"id":"a1","on":true}`},
		{"playlists", `{}`},
		{"playlist", `{"id":"p1"}`},
		{"addToPlaylist", `{"id":"p1","trackIds":["t1"]}`},
		{"movePlaylistTrack", `{"id":"p1","from":0,"to":1}`},
		{"removeFromPlaylist", `{"id":"p1","trackIds":["t1"]}`},
		{"savePlaylist", `{"id":"p1","on":true}`},
		{"createPlaylist", `{"name":"Temp"}`},
		{"renamePlaylist", `{"id":"p1","name":"Renamed"}`},
		{"shows", `{}`},
		{"show", `{"id":"s1","offset":0}`},
		{"subscribeShow", `{"id":"s1","on":true}`},
		{"stations", `{}`},
		{"stationNext", `{"id":"st1"}`},
		{"postComment", `{"trackId":"t1","text":"nice"}`},
		{"comments", `{"trackId":"t1","offset":0}`},
		{"likeComment", `{"trackId":"t1","commentId":"c1","on":true}`},
		{"lyrics", `{"id":"t1"}`},
		{"stream", `{"id":"t1","quality":"high"}`},
		{"remoteDevices", `{}`},
		{"remoteUse", `{"deviceId":"d1"}`},
		{"remotePlay", `{"ids":["t1"],"start":0,"position":0}`},
		{"remotePause", `{}`},
		{"remoteResume", `{}`},
		{"remoteSeek", `{"position":1000}`},
		{"remoteVolume", `{"percent":50}`},
		{"remoteState", `{}`},
		{"deletePlaylist", `{"id":"p1"}`},
		{"signOut", `{}`},
	}

	seen := map[string]bool{}
	for _, tc := range cases {
		seen[tc.method] = true
		if _, err := m.Call("demo", tc.method, []byte(tc.params)); err != nil {
			t.Fatalf("method %s failed: %v", tc.method, err)
		}
	}
	if len(seen) != 46 {
		t.Fatalf("expected 46 distinct methods tested, got %d", len(seen))
	}
}

// Regression tests converted directly from Fable & Sol Phase 1.1 gate review findings:
// B1 (Discover/repeat Init sweeping pending/live dirs), H1 (cancel during playback storage/prompt isolation),
// H2 (CancelSignIn TOCTOU against slow cancelWebSignIn + attempt B), H3 (corrupt reload rollback),
// M1 (KeepLocal rejects repo-locked data), M2 (web cancel -> QR fallback succeeds), M3 (concurrent reload calls).
func TestReviewRegressions_DiscoverPendingRepeatInitAndRollback(t *testing.T) {
	pluginsDir := t.TempDir()
	dataDir := t.TempDir()

	m := NewManager()
	t.Cleanup(m.CloseAll)
	if err := m.Init(pluginsDir, dataDir, "0.1.25", "zh-CN", 64<<20); err != nil {
		t.Fatal(err)
	}

	// Install v1.
	src := t.TempDir()
	_ = os.WriteFile(filepath.Join(src, "plugin.json"), []byte(`{"id":"reg-p","version":"1.0.0"}`), 0o644)
	_ = os.WriteFile(filepath.Join(src, "index.js"), []byte(`export function suggest() { return ["v1"]; }`), 0o644)
	pd1, err := m.OpenLocal(src)
	if err != nil {
		t.Fatal(err)
	}
	snap1, err := m.ConfirmInstallWithMode(pd1.PendingID, plugin.DataModeDefault)
	if err != nil {
		t.Fatal(err)
	}

	// B1a: OpenLocal -> Discover() -> ConfirmInstall MUST NOT delete .installing-*!
	_ = os.WriteFile(filepath.Join(src, "index.js"), []byte(`export function suggest() { return ["v2"]; }`), 0o644)
	pd2, err := m.OpenLocal(src)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := m.Discover(); err != nil {
		t.Fatal(err)
	}
	m.RetainSession("reg-p")
	snap2, err := m.ConfirmInstallWithMode(pd2.PendingID, plugin.DataModeKeepLocal)
	if err != nil || !snap2.PendingSwap {
		t.Fatalf("ConfirmInstall after Discover failed: %+v %v", snap2, err)
	}

	// B1b: Repeat Init() during deferred swap MUST NOT delete live v1 dir!
	if err := m.Init(pluginsDir, dataDir, "0.1.25", "zh-CN", 64<<20); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(snap1.Dir); err != nil {
		t.Fatalf("repeat Init deleted live v1 dir %q: %v", snap1.Dir, err)
	}
	if err := m.ReleaseSession("reg-p"); err != nil {
		t.Fatal(err)
	}
	r2, err := m.Call("reg-p", "suggest", nil)
	if err != nil || r2.([]string)[0] != "v2" {
		t.Fatalf("expected v2 after release, got %#v (%v)", r2, err)
	}

	// H3: Corrupting the active version target causes ReloadPlugin to fail WITHOUT losing the live plugin!
	curDir, ok := plugin.ResolvePluginDir(pluginsDir, "reg-p")
	if !ok {
		t.Fatal("missing active dir")
	}
	origJS, _ := os.ReadFile(filepath.Join(curDir, "index.js"))
	_ = os.WriteFile(filepath.Join(curDir, "index.js"), []byte(`export function (`), 0o644)
	if _, err := m.ReloadPlugin("reg-p"); err == nil {
		t.Fatal("expected syntax error on corrupt reload")
	}
	// Existing instance MUST still be registered and callable!
	rStill, err := m.Call("reg-p", "suggest", nil)
	if err != nil || rStill.([]string)[0] != "v2" {
		t.Fatalf("live plugin disappeared after failed reload: %#v (%v)", rStill, err)
	}
	_ = os.WriteFile(filepath.Join(curDir, "index.js"), origJS, 0o644)

	// M3: Concurrent calls during ReloadPlugin must wait cleanly instead of returning notFound.
	var wg sync.WaitGroup
	var notFoundCount atomic.Int32
	stopCalls := make(chan struct{})
	for i := 0; i < 4; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for {
				select {
				case <-stopCalls:
					return
				default:
					if _, err := m.Call("reg-p", "suggest", nil); errors.Is(err, ErrNotFound) {
						notFoundCount.Add(1)
					}
				}
			}
		}()
	}
	for i := 0; i < 5; i++ {
		if _, err := m.ReloadPlugin("reg-p"); err != nil {
			t.Fatalf("reload %d failed: %v", i, err)
		}
	}
	close(stopCalls)
	wg.Wait()
	if n := notFoundCount.Load(); n != 0 {
		t.Fatalf("observed %d spurious ErrNotFound during concurrent reloads", n)
	}
}

func TestReviewRegressions_PlaybackCancelStorageFenceSlowWebCBAndFallback(t *testing.T) {
	pluginsDir := t.TempDir()
	dataDir := t.TempDir()

	m := NewManager()
	t.Cleanup(m.CloseAll)
	if err := m.Init(pluginsDir, dataDir, "0.1.25", "zh-CN", 64<<20); err != nil {
		t.Fatal(err)
	}

	// H1: Uncooperative QR plugin cancelled during playback MUST NOT write storage or leak prompts!
	src := t.TempDir()
	_ = os.WriteFile(filepath.Join(src, "plugin.json"), []byte(`{"id":"uncoop","version":"1.0.0"}`), 0o644)
	_ = os.WriteFile(filepath.Join(src, "index.js"), []byte(`
export async function signIn() {
  host.signInPrompt({ qr: "qr-1", text: "first" });
  await new Promise((r) => setTimeout(r, 150));
  host.signInPrompt({ qr: "qr-late", text: "late" });
  try { host.storage.set("tok", "from-cancelled"); } catch (_) {}
  return { id: "u1", name: "u1" };
}
export function suggest() { return [String(host.storage.get("tok") || "clean")]; }`), 0o644)

	pd, err := m.OpenLocal(src)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := m.ConfirmInstallWithMode(pd.PendingID, plugin.DataModeDefault); err != nil {
		t.Fatal(err)
	}

	var pmu sync.Mutex
	var gotPrompts []string
	firstPrompt := make(chan struct{}, 2)
	m.SetSignInPromptAttemptHandler(func(pluginID, attemptID string, prompt music.SignInPrompt) {
		pmu.Lock()
		gotPrompts = append(gotPrompts, attemptID+":"+prompt.QR)
		pmu.Unlock()
		select {
		case firstPrompt <- struct{}{}:
		default:
		}
	})

	m.RetainSession("uncoop")
	errCh := make(chan error, 1)
	go func() {
		_, err := m.SignIn("uncoop", "att-1")
		errCh <- err
	}()
	<-firstPrompt
	if !m.CancelSignIn("uncoop", "att-1") {
		t.Fatal("CancelSignIn failed")
	}
	if err := <-errCh; !errors.Is(err, plugin.ErrCancelled) {
		t.Fatalf("expected ErrCancelled, got %v", err)
	}
	// Wait past 150ms late timer.
	time.Sleep(250 * time.Millisecond)
	pmu.Lock()
	for _, pr := range gotPrompts {
		if pr == ":qr-late" || pr == "att-1:qr-late" {
			pmu.Unlock()
			t.Fatalf("leaked late prompt after cancel: %v", gotPrompts)
		}
	}
	pmu.Unlock()
	if err := m.ReleaseSession("uncoop"); err != nil {
		t.Fatal(err)
	}
	res, err := m.Call("uncoop", "suggest", nil)
	if err != nil || res.([]string)[0] != "clean" {
		t.Fatalf("cancelled signIn leaked storage to disk: %#v (%v)", res, err)
	}

	// H2: Slow cancelWebSignIn callback MUST NOT race attempt B!
	m.SetCancelWebSignInHandler(func(pluginID, attemptID string) {
		time.Sleep(150 * time.Millisecond)
	})
	errA := make(chan error, 1)
	go func() {
		_, err := m.SignIn("uncoop", "att-slow-A")
		errA <- err
	}()
	<-firstPrompt
	m.CancelSignIn("uncoop", "att-slow-A")
	if err := <-errA; !errors.Is(err, plugin.ErrCancelled) {
		t.Fatalf("att-slow-A expected ErrCancelled, got %v", err)
	}
	// Immediately start attempt B right after cancel returns — must succeed cleanly!
	resB, err := m.SignIn("uncoop", "att-slow-B")
	if err != nil || resB == nil || resB.Account == nil {
		t.Fatalf("attempt B raced slow cancelWebSignIn: %+v %v", resB, err)
	}

	// M2: WebView cancelled -> plugin falls back to QR and succeeds -> SignIn MUST succeed!
	fbSrc := t.TempDir()
	_ = os.WriteFile(filepath.Join(fbSrc, "plugin.json"), []byte(`{"id":"fallback-p","permissions":{"network":["music.163.com"]}}`), 0o644)
	_ = os.WriteFile(filepath.Join(fbSrc, "index.js"), []byte(`
export async function signIn() {
  try {
    await host.webSignIn({ url: "https://music.163.com/", cookiesOf: "https://music.163.com/", until: ["MUSIC_U"] });
  } catch (_) {
    host.storage.set("cookie", "QR_COOKIE");
    return { id: "qr-user", name: "QR Fallback" };
  }
}`), 0o644)
	pdFB, err := m.OpenLocal(fbSrc)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := m.ConfirmInstallWithMode(pdFB.PendingID, plugin.DataModeDefault); err != nil {
		t.Fatal(err)
	}
	plugin.SetWebSignIn(func(plugin.WebSignIn) (string, error) { return "", plugin.ErrCancelled })
	t.Cleanup(func() { plugin.SetWebSignIn(nil) })

	fbRes, err := m.SignIn("fallback-p", "fb-1")
	if err != nil || fbRes == nil || fbRes.Account == nil || fbRes.Account.ID != "qr-user" {
		t.Fatalf("expected QR fallback success after WebView cancel, got %+v %v", fbRes, err)
	}

	// M1: Corrupted .origin.json with persisted GitHub repo lock MUST NOT allow KeepLocal!
	if err := plugin.WriteOriginLock(dataDir, "uncoop", "alice/netease"); err != nil {
		t.Fatal(err)
	}
	pdLocal, err := m.OpenLocal(src)
	if err != nil {
		t.Fatal(err)
	}
	if pdLocal.LocalUpdate {
		t.Fatalf("expected LocalUpdate=false when persisted lock belongs to alice/netease: %+v", pdLocal)
	}
	if _, err := m.ConfirmInstallWithMode(pdLocal.PendingID, plugin.DataModeKeepLocal); ErrorCode(err) != "originConflict" {
		t.Fatalf("KeepLocal must reject repo-locked data, got %v", err)
	}
	m.DiscardPending(pdLocal.PendingID)
}
