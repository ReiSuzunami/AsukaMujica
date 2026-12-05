package plugin

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/AsukaMujica/mygo-bridge/pkg/music"
)

func TestRedactLogMatchesSharedVectors(t *testing.T) {
	rawJSON, err := os.ReadFile(filepath.Join("..", "..", "..", "..", "tests", "redaction_vectors.json"))
	if err != nil {
		t.Fatalf("read shared redaction vectors: %v", err)
	}
	var suite struct {
		MaxChars int `json:"maxChars"`
		Vectors  []struct {
			Name     string `json:"name"`
			Input    string `json:"input"`
			Expected string `json:"expected"`
		} `json:"vectors"`
	}
	if err := json.Unmarshal(rawJSON, &suite); err != nil {
		t.Fatalf("parse shared redaction vectors: %v", err)
	}
	if suite.MaxChars != maxLogChars {
		t.Fatalf("maxLogChars=%d disagrees with shared vector maxChars=%d", maxLogChars, suite.MaxChars)
	}
	for _, tc := range suite.Vectors {
		got := RedactLog(tc.Input)
		if got != tc.Expected {
			t.Errorf("vector %q:\n  input: %q\n  got:   %q\n  want:  %q", tc.Name, tc.Input, got, tc.Expected)
		}
	}
	long := strings.Repeat("x ", 300)
	trunc := RedactLog(long)
	if r := []rune(trunc); len(r) != maxLogChars || r[len(r)-1] != '…' {
		t.Fatalf("expected truncated length %d ending in ellipsis, got len=%d tail=%q", maxLogChars, len(r), trunc[len(trunc)-4:])
	}
}

func TestPluginHTTPClientRedirectMatrix(t *testing.T) {
	// 1. Cross-site 302: strips Cookie, Authorization, and custom *token* headers,
	//    while preserving Referer, Origin, User-Agent, Range, and Content-Type.
	var gotCookie, gotAuth, gotCustom, gotReferer, gotOrigin, gotUA, gotRange string
	other := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotCookie = r.Header.Get("Cookie")
		gotAuth = r.Header.Get("Authorization")
		gotCustom = r.Header.Get("X-Plugin-Token")
		gotReferer = r.Header.Get("Referer")
		gotOrigin = r.Header.Get("Origin")
		gotUA = r.Header.Get("User-Agent")
		gotRange = r.Header.Get("Range")
		w.WriteHeader(http.StatusOK)
	}))
	defer other.Close()

	otherPort := mustParseURL(t, other.URL).Port()
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "http://localhost:"+otherPort+"/audio", http.StatusFound)
	}))
	defer origin.Close()

	client := newPluginHTTPClient()
	req, err := http.NewRequest("GET", origin.URL+"/start", nil)
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Cookie", "MUSIC_U=secret")
	req.Header.Set("Authorization", "Bearer top-secret")
	req.Header.Set("X-Plugin-Token", "top-secret")
	req.Header.Set("Referer", "https://www.bilibili.com/")
	req.Header.Set("Origin", "https://www.bilibili.com")
	req.Header.Set("User-Agent", "mygo-test")
	req.Header.Set("Range", "bytes=0-10")

	res, err := client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	res.Body.Close()
	if gotCookie != "" || gotAuth != "" || gotCustom != "" {
		t.Fatalf("cross-site redirect leaked credentials: cookie=%q auth=%q custom=%q", gotCookie, gotAuth, gotCustom)
	}
	if gotReferer != "https://www.bilibili.com/" || gotOrigin != "https://www.bilibili.com" || gotUA != "mygo-test" || gotRange != "bytes=0-10" {
		t.Fatalf("cross-site redirect dropped non-credential headers: referer=%q origin=%q ua=%q range=%q", gotReferer, gotOrigin, gotUA, gotRange)
	}

	// 2. Bounce redirect A -> B -> A permanently strips credentials while preserving Content-Type and Referer.
	var bouncedCustom, bouncedCT, bouncedReferer string
	var srvA *httptest.Server
	srvB := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, srvA.URL+"/final", http.StatusTemporaryRedirect)
	}))
	defer srvB.Close()
	srvA = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/start" {
			http.Redirect(w, r, srvB.URL+"/hop", http.StatusTemporaryRedirect)
			return
		}
		bouncedCustom = r.Header.Get("X-Plugin-Token")
		bouncedCT = r.Header.Get("Content-Type")
		bouncedReferer = r.Header.Get("Referer")
		w.WriteHeader(http.StatusOK)
	}))
	defer srvA.Close()
	reqBounce, _ := http.NewRequest("POST", srvA.URL+"/start", strings.NewReader(`{"x":1}`))
	reqBounce.Header.Set("X-Plugin-Token", "bounce-secret")
	reqBounce.Header.Set("Content-Type", "application/json")
	reqBounce.Header.Set("Referer", "https://music.example.com/")
	resBounce, err := client.Do(reqBounce)
	if err != nil {
		t.Fatal(err)
	}
	resBounce.Body.Close()
	if bouncedCustom != "" {
		t.Fatalf("A->B->A bounce redirect re-attached X-Plugin-Token=%q", bouncedCustom)
	}
	if bouncedCT != "application/json" || bouncedReferer != "https://music.example.com/" {
		t.Fatalf("bounce redirect dropped non-credential headers: ct=%q referer=%q", bouncedCT, bouncedReferer)
	}

	// 3. Same-host http -> https upgrade keeps Cookie & Authorization.
	upgradePrev, _ := http.NewRequest("GET", "http://music.example.com/a", nil)
	upgradeNext, _ := http.NewRequest("GET", "https://music.example.com/b", nil)
	upgradeNext.Header.Set("Cookie", "sid=1")
	upgradeNext.Header.Set("Authorization", "Bearer abc")
	upgradeNext.Header.Set("Referer", "http://music.example.com/")
	if err := music.RedirectStripCredentials(upgradeNext, []*http.Request{upgradePrev}); err != nil {
		t.Fatal(err)
	}
	if upgradeNext.Header.Get("Cookie") != "sid=1" || upgradeNext.Header.Get("Authorization") != "Bearer abc" {
		t.Fatalf("http->https same-host upgrade dropped credentials: %v", upgradeNext.Header)
	}

	// 4. Subdomain redirect keeps credentials and Referer.
	subPrev, _ := http.NewRequest("GET", "https://example.com/a", nil)
	subNext, _ := http.NewRequest("GET", "https://cdn.example.com/b", nil)
	subNext.Header.Set("Cookie", "sid=1")
	subNext.Header.Set("Referer", "https://example.com/")
	if err := music.RedirectStripCredentials(subNext, []*http.Request{subPrev}); err != nil {
		t.Fatal(err)
	}
	if subNext.Header.Get("Cookie") != "sid=1" || subNext.Header.Get("Referer") != "https://example.com/" {
		t.Fatalf("subdomain redirect dropped headers: %v", subNext.Header)
	}

	// 5. https -> http downgrade (even same host) strips credentials AND Referer.
	downPrev, _ := http.NewRequest("GET", "https://example.com/a", nil)
	downNext, _ := http.NewRequest("GET", "http://example.com/b", nil)
	downNext.Header.Set("Cookie", "sid=1")
	downNext.Header.Set("Authorization", "Bearer abc")
	downNext.Header.Set("X-Session-Id", "s1")
	downNext.Header.Set("Referer", "https://example.com/private")
	downNext.Header.Set("User-Agent", "mygo-test")
	if err := music.RedirectStripCredentials(downNext, []*http.Request{downPrev}); err != nil {
		t.Fatal(err)
	}
	if downNext.Header.Get("Cookie") != "" || downNext.Header.Get("Authorization") != "" || downNext.Header.Get("X-Session-Id") != "" || downNext.Header.Get("Referer") != "" {
		t.Fatalf("https->http downgrade leaked credentials or Referer: %v", downNext.Header)
	}
	if downNext.Header.Get("User-Agent") != "mygo-test" {
		t.Fatalf("https->http downgrade dropped User-Agent")
	}
}

func mustParseURL(t *testing.T, raw string) *url.URL {
	t.Helper()
	u, err := url.Parse(raw)
	if err != nil {
		t.Fatal(err)
	}
	return u
}

func TestStorageWriteFailureRollsBackInMemoryMap(t *testing.T) {
	dir := t.TempDir()
	dataRoot := t.TempDir()
	// Make storage.json a directory so atomic write/rename fails deterministically.
	_ = os.WriteFile(filepath.Join(dir, "plugin.json"), []byte(`{"id":"rb","version":"1.0.0"}`), 0o644)
	_ = os.WriteFile(filepath.Join(dir, "index.js"), []byte(`
export function tryWrite() {
  let errMsg = "";
  try { host.storage.set("k", "BAD"); } catch (e) { errMsg = String(e); }
  return { err: errMsg, val: host.storage.get("k") ?? null };
}`), 0o644)

	p, err := Load(dir, dataRoot)
	if err != nil {
		t.Fatal(err)
	}
	defer p.Close()
	// Block dataDir/<id>/storage.json by placing a non-empty directory there.
	blocker := filepath.Join(dataRoot, "rb", "storage.json")
	if err := os.MkdirAll(filepath.Join(blocker, "keep"), 0o700); err != nil {
		t.Fatal(err)
	}
	var out struct {
		Err string  `json:"err"`
		Val *string `json:"val"`
	}
	if err := p.call("tryWrite", nil, &out); err != nil {
		t.Fatal(err)
	}
	if out.Err == "" {
		t.Fatal("expected storage.set to fail when storage.json is a non-empty directory")
	}
	if out.Val != nil {
		t.Fatalf("failed storage.set mutated in-memory map: got %q", *out.Val)
	}
	if p.StorageWrites() != 0 {
		t.Fatalf("expected 0 completed storage writes, got %d", p.StorageWrites())
	}
}

func TestReadOriginLockRejectsMalformedJSON(t *testing.T) {
	dataDir := t.TempDir()
	pDir := filepath.Join(dataDir, "bad-lock")
	if err := os.MkdirAll(pDir, 0o700); err != nil {
		t.Fatal(err)
	}
	for _, raw := range []string{`{}`, `null`, `{"repo":null}`, `not-json`} {
		if err := os.WriteFile(filepath.Join(pDir, originLockFile), []byte(raw), 0o600); err != nil {
			t.Fatal(err)
		}
		if repo, ok := ReadOriginLock(dataDir, "bad-lock"); ok || repo != "" {
			t.Fatalf("expected malformed lock %s to be rejected, got repo=%q ok=%v", raw, repo, ok)
		}
	}
	// Explicit empty string repo IS a valid local lock.
	if err := os.WriteFile(filepath.Join(pDir, originLockFile), []byte(`{"repo":""}`), 0o600); err != nil {
		t.Fatal(err)
	}
	if repo, ok := ReadOriginLock(dataDir, "bad-lock"); !ok || repo != "" {
		t.Fatalf("expected explicit local lock to succeed, got repo=%q ok=%v", repo, ok)
	}
}

func TestLoadRefusesOriginLockMismatch(t *testing.T) {
	dir := t.TempDir()
	dataDir := t.TempDir()
	_ = os.WriteFile(filepath.Join(dir, "plugin.json"), []byte(`{"id":"mismatch","version":"1.0.0"}`), 0o644)
	_ = os.WriteFile(filepath.Join(dir, "index.js"), []byte(`export function suggest() { return ["a"]; }`), 0o644)
	_ = os.WriteFile(filepath.Join(dir, originFile), []byte(`{"repo":"alice/repo-a","version":"1.0.0"}`), 0o644)
	if err := WriteOriginLock(dataDir, "mismatch", "bob/repo-b"); err != nil {
		t.Fatal(err)
	}
	if p, err := Load(dir, dataDir); err == nil {
		p.Close()
		t.Fatal("expected Load to refuse plugin whose origin disagrees with .origin-lock.json")
	}
	// Local dir (no .origin.json) with GitHub lock must also be refused.
	_ = os.Remove(filepath.Join(dir, originFile))
	if p, err := Load(dir, dataDir); err == nil {
		p.Close()
		t.Fatal("expected Load to refuse local plugin under GitHub .origin-lock.json")
	}
	// Matching local lock loads cleanly.
	if err := WriteOriginLock(dataDir, "mismatch", ""); err != nil {
		t.Fatal(err)
	}
	p, err := Load(dir, dataDir)
	if err != nil {
		t.Fatalf("expected matching local lock to load, got %v", err)
	}
	p.Close()
}

func TestGitHubInstallClientHTTPSOnlyAndPATOriginLock(t *testing.T) {
	// 1. Non-HTTPS initial URL rejected whenever githubAPI is HTTPS.
	oldAPI := githubAPI
	githubAPI = "https://api.github.com"
	t.Cleanup(func() { githubAPI = oldAPI })
	if res, err := githubSend("http://api.github.com/repos/a/b", ""); err == nil {
		res.Body.Close()
		t.Fatal("expected githubSend to reject http:// URL when githubAPI is HTTPS")
	}

	// 2. HTTPS -> HTTP redirect rejected by checkGitHubInstallRedirect.
	httpTarget := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
	}))
	defer httpTarget.Close()

	tlsOrigin := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, httpTarget.URL+"/downgrade", http.StatusFound)
	}))
	defer tlsOrigin.Close()

	tlsClient := tlsOrigin.Client()
	tlsClient.CheckRedirect = checkGitHubInstallRedirect
	req, _ := http.NewRequest("GET", tlsOrigin.URL+"/start", nil)
	req.Header.Set("Authorization", "Bearer ghp_secret")
	if res, err := tlsClient.Do(req); err == nil {
		res.Body.Close()
		t.Fatal("expected HTTPS->HTTP redirect on GitHub client to be rejected")
	}

	// 3. HTTPS cross-origin redirect succeeds over HTTPS but strips PAT Authorization & Cookie.
	var gotAuth, gotCookie string
	tlsOther := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotAuth = r.Header.Get("Authorization")
		gotCookie = r.Header.Get("Cookie")
		w.WriteHeader(http.StatusOK)
	}))
	defer tlsOther.Close()

	tlsAPI := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, tlsOther.URL+"/asset.zip", http.StatusFound)
	}))
	defer tlsAPI.Close()

	githubAPI = tlsAPI.URL
	// Use a client trusting both test TLS servers' certs via tls.Config.
	c := tlsOther.Client()
	c.CheckRedirect = checkGitHubInstallRedirect
	// Trust tlsAPI's cert too by cloning tlsOther's transport RootCAs.
	tr := c.Transport.(*http.Transport).Clone()
	tr.TLSClientConfig.RootCAs.AddCert(tlsAPI.Certificate())
	c.Transport = tr

	req2, _ := http.NewRequest("GET", tlsAPI.URL+"/repos/o/r/releases/assets/1", nil)
	req2.Header.Set("Authorization", "Bearer ghp_secret_pat")
	req2.Header.Set("Cookie", "sid=123")
	res2, err := c.Do(req2)
	if err != nil {
		t.Fatalf("expected HTTPS cross-origin redirect to succeed, got %v", err)
	}
	res2.Body.Close()
	if gotAuth != "" || gotCookie != "" {
		t.Fatalf("GitHub cross-origin redirect leaked credentials: auth=%q cookie=%q", gotAuth, gotCookie)
	}
}

func TestSetSettingWriteFailureLeavesInMemoryUnchanged(t *testing.T) {
	dir := t.TempDir()
	dataRoot := t.TempDir()
	_ = os.WriteFile(filepath.Join(dir, "plugin.json"), []byte(`{"id":"set-rb","version":"1.0.0"}`), 0o644)
	_ = os.WriteFile(filepath.Join(dir, "index.js"), []byte(`export function suggest() { return [host.setting("server") || "old"]; }`), 0o644)

	p, err := Load(dir, dataRoot)
	if err != nil {
		t.Fatal(err)
	}
	defer p.Close()
	if persisted, err := p.SetSettingWithStatus("server", "https://account-a.example.com"); err != nil || !persisted {
		t.Fatalf("initial SetSettingWithStatus failed: persisted=%v err=%v", persisted, err)
	}
	// Replace settings.json with a non-empty directory so atomic rename fails deterministically.
	settingsPath := filepath.Join(dataRoot, "set-rb", "settings.json")
	if err := os.Remove(settingsPath); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(settingsPath, "keep"), 0o700); err != nil {
		t.Fatal(err)
	}
	if persisted, err := p.SetSettingWithStatus("server", "https://account-b.example.com"); err == nil || persisted {
		t.Fatalf("expected disk write failure with persisted=false, got persisted=%v err=%v", persisted, err)
	}
	if got := p.Setting("server"); got != "https://account-a.example.com" {
		t.Fatalf("failed SetSetting mutated in-memory setting: got %q", got)
	}
}
