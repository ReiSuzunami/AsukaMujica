package plugin

import (
	"context"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestVersionedInstallCrashRecoveryAndLegacyMigration(t *testing.T) {
	pluginsDir := t.TempDir()
	dataDir := t.TempDir()

	// 1. Seed a legacy flat plugin directory plugins/legacy/ (and also test an ID containing "__v").
	legacyDir := filepath.Join(pluginsDir, "legacy__v2")
	if err := os.MkdirAll(legacyDir, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(legacyDir, "plugin.json"), []byte(`{"id":"legacy__v2","version":"1.0.0"}`), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(legacyDir, "index.js"), []byte(`export function suggest() { return ["v1"]; }`), 0o644); err != nil {
		t.Fatal(err)
	}

	resolved, ok := ResolvePluginDir(pluginsDir, "legacy__v2")
	if !ok || resolved != legacyDir {
		t.Fatalf("expected legacy resolve %q, got %q (%v)", legacyDir, resolved, ok)
	}

	// 2. Stage v2 and install via versioned directory inside .versions/<id>/.
	v2Src := t.TempDir()
	_ = os.WriteFile(filepath.Join(v2Src, "plugin.json"), []byte(`{"id":"legacy__v2","version":"2.0.0"}`), 0o644)
	_ = os.WriteFile(filepath.Join(v2Src, "index.js"), []byte(`export function suggest() { return ["v2"]; }`), 0o644)
	pd, err := Open(v2Src, pluginsDir)
	if err != nil {
		t.Fatal(err)
	}
	_, v2Dir, err := pd.InstallVersionedWithOriginLock(pluginsDir, dataDir, DataModeKeepLocal)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(v2Dir, filepath.Join(versionsRootName, "legacy__v2")) {
		t.Fatalf("expected versioned dir inside .versions/legacy__v2/, got %q", v2Dir)
	}

	// 3. Simulate crash artifacts: orphaned version dir inside .versions/ + .active-*.tmp + .installing-stale.
	orphanDir := filepath.Join(pluginsDir, versionsRootName, "legacy__v2", "999-orphan")
	_ = os.MkdirAll(orphanDir, 0o755)
	_ = os.WriteFile(filepath.Join(orphanDir, "plugin.json"), []byte(`{"id":"legacy__v2","version":"9.9.9"}`), 0o644)
	_ = os.WriteFile(filepath.Join(pluginsDir, ".active-legacy__v2-deadbeef.tmp"), []byte(`{`), 0o644)
	_ = os.MkdirAll(filepath.Join(pluginsDir, ".installing-crashed"), 0o755)

	// DiscoverPluginDirs must ONLY return the active pointer target (v2Dir).
	discovered, err := DiscoverPluginDirs(pluginsDir)
	if err != nil {
		t.Fatal(err)
	}
	if len(discovered) != 1 || discovered["legacy__v2"] != v2Dir {
		t.Fatalf("expected only active v2Dir %q, got %#v", v2Dir, discovered)
	}

	// Per-plugin sweep with keepDir=legacyDir keeps legacyDir while cleaning orphan.
	SweepPluginVersions(pluginsDir, "legacy__v2", legacyDir)
	if _, err := os.Stat(legacyDir); err != nil {
		t.Fatalf("expected kept legacyDir to remain during live session: %v", err)
	}
	if _, err := os.Stat(orphanDir); !os.IsNotExist(err) {
		t.Fatalf("expected orphan version dir to be swept")
	}

	// Cold-start sweep removes leftover staging, pointer tmp, and superseded legacy flat folder.
	SweepColdStart(pluginsDir)
	if _, err := os.Stat(legacyDir); !os.IsNotExist(err) {
		t.Fatalf("expected superseded legacyDir to be swept on cold start")
	}
	if _, err := os.Stat(filepath.Join(pluginsDir, ".installing-crashed")); !os.IsNotExist(err) {
		t.Fatalf("expected stale .installing-crashed to be swept on cold start")
	}
	if _, err := os.Stat(v2Dir); err != nil {
		t.Fatalf("active v2Dir must remain intact: %v", err)
	}
}

func TestWaitForRedirectSecurityHTMLAndCancellation(t *testing.T) {
	// 1. Verify HTML escaping, fixed mygo-music://auth-complete link, headers, GET-only, exact path (with or without leading /), and zero query echo.
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	type res struct {
		q   map[string]any
		err error
	}
	ch := make(chan res, 1)
	port := 48927
	go func() {
		// Deliberately pass "cb" without leading slash to test normalization.
		q, err := awaitRedirect(ctx, nil, port, "cb", `<script>alert("xss")</script> Done`, 5*time.Second)
		ch <- res{q, err}
	}()

	var resp *http.Response
	var err error
	deadline := time.Now().Add(2 * time.Second)
	for {
		postResp, perr := http.Post("http://127.0.0.1:48927/cb?code=bad", "text/plain", nil)
		if perr == nil {
			postResp.Body.Close()
			if postResp.StatusCode != http.StatusMethodNotAllowed {
				t.Fatalf("expected 405 on POST, got %d", postResp.StatusCode)
			}
			wrongResp, werr := http.Get("http://127.0.0.1:48927/other?code=bad")
			if werr != nil {
				t.Fatal(werr)
			}
			wrongResp.Body.Close()
			if wrongResp.StatusCode != http.StatusNotFound {
				t.Fatalf("expected 404 on wrong path, got %d", wrongResp.StatusCode)
			}
			resp, err = http.Get("http://127.0.0.1:48927/cb?code=SECRET_OAUTH_CODE&state=s1")
			if err != nil {
				t.Fatal(err)
			}
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("listener did not start: %v", perr)
		}
		time.Sleep(15 * time.Millisecond)
	}
	defer resp.Body.Close()
	bodyBytes, _ := io.ReadAll(resp.Body)
	body := string(bodyBytes)

	if ct := resp.Header.Get("Content-Type"); !strings.HasPrefix(ct, "text/html") {
		t.Fatalf("expected text/html Content-Type, got %q", ct)
	}
	if cc := resp.Header.Get("Cache-Control"); cc != "no-store" {
		t.Fatalf("expected Cache-Control: no-store, got %q", cc)
	}
	if rp := resp.Header.Get("Referrer-Policy"); rp != "no-referrer" {
		t.Fatalf("expected Referrer-Policy: no-referrer, got %q", rp)
	}
	if strings.Contains(body, "<script>") {
		t.Fatalf("unescaped script tag in HTML body: %s", body)
	}
	if !strings.Contains(body, "&lt;script&gt;") {
		t.Fatalf("expected escaped message in HTML body: %s", body)
	}
	if !strings.Contains(body, `href="mygo-music://auth-complete"`) {
		t.Fatalf("missing fixed parameterless auth-complete link: %s", body)
	}
	if strings.Contains(body, "SECRET_OAUTH_CODE") {
		t.Fatalf("query parameter leaked into HTML body: %s", body)
	}

	r := <-ch
	if r.err != nil || r.q["code"] != "SECRET_OAUTH_CODE" || r.q["state"] != "s1" {
		t.Fatalf("unexpected awaitRedirect result: %#v, %v", r.q, r.err)
	}

	// 2. Verify context cancellation immediately releases the bound port.
	ctx2, cancel2 := context.WithCancel(context.Background())
	ch2 := make(chan error, 1)
	go func() {
		_, err := awaitRedirect(ctx2, nil, port, "/cb", "ok", 30*time.Second)
		ch2 <- err
	}()
	time.Sleep(50 * time.Millisecond)
	cancel2()
	select {
	case err := <-ch2:
		if err != ErrCancelled {
			t.Fatalf("expected ErrCancelled, got %v", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("awaitRedirect did not exit immediately on cancel")
	}

	// Port must be immediately reusable after cancellation.
	ctx3, cancel3 := context.WithCancel(context.Background())
	ch3 := make(chan error, 1)
	go func() {
		_, err := awaitRedirect(ctx3, nil, port, "/cb", "ok", 30*time.Second)
		ch3 <- err
	}()
	time.Sleep(50 * time.Millisecond)
	cancel3()
	if err := <-ch3; err != ErrCancelled {
		t.Fatalf("rebind after cancel failed: %v", err)
	}
}
