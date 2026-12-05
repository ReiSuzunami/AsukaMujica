package plugin

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"runtime"
	"strings"
	"sync"
	"testing"
)

func TestSetGitHubMirrorNormalizationAndValidation(t *testing.T) {
	t.Cleanup(func() { _, _ = SetGitHubMirror("") })

	valid := []struct {
		in   string
		want string
	}{
		{"", ""},
		{"   ", ""},
		{"https://edgeone.gh-proxy.org", "https://edgeone.gh-proxy.org"},
		{"https://edgeone.gh-proxy.org/", "https://edgeone.gh-proxy.org"},
		{"HTTPS://EdgeOne.GH-Proxy.ORG:443///", "https://edgeone.gh-proxy.org"},
		{"hk.gh-proxy.org", "https://hk.gh-proxy.org"},
		{"cdn.gh-proxy.org/", "https://cdn.gh-proxy.org"},
		{"https://proxy.example.com:8443/gh/", "https://proxy.example.com:8443/gh"},
		{"https://proxy.example.com:08443/gh/", "https://proxy.example.com:8443/gh"},
		{"https://[::1]:8443/prefix/", "https://[::1]:8443/prefix"},
		{"https://192.168.1.10:9443", "https://192.168.1.10:9443"},
	}
	for _, tc := range valid {
		got, err := SetGitHubMirror(tc.in)
		if err != nil {
			t.Errorf("SetGitHubMirror(%q) unexpected error: %v", tc.in, err)
			continue
		}
		if got != tc.want {
			t.Errorf("SetGitHubMirror(%q) = %q, want %q", tc.in, got, tc.want)
		}
		if cur := GitHubMirror(); cur != tc.want {
			t.Errorf("GitHubMirror() after %q = %q, want %q", tc.in, cur, tc.want)
		}
	}

	// Keep a known-good mirror active to confirm rejected inputs do NOT overwrite it.
	if _, err := SetGitHubMirror("https://edgeone.gh-proxy.org"); err != nil {
		t.Fatal(err)
	}

	invalid := []string{
		"http://edgeone.gh-proxy.org",
		"http:edgeone.gh-proxy.org",
		"ftp://edgeone.gh-proxy.org",
		"javascript:alert(1)",
		"//edgeone.gh-proxy.org",
		"/relative/path",
		"https://",
		"https://user:pass@edgeone.gh-proxy.org",
		"https://edgeone.gh-proxy.org?foo=1",
		"https://edgeone.gh-proxy.org#frag",
		"https://edgeone.gh-proxy.org/../etc",
		"https://edgeone.gh-proxy.org/%2e%2e/etc",
		"https://edgeone.gh-proxy.org/a%2fb",
		"https://edgeone.gh-proxy.org/https://github.com/a/b",
		"https://edgeone.gh-proxy.org:0",
		"https://edgeone.gh-proxy.org:99999",
		"https://edgeone.gh-proxy.org\\bad",
		"https://edgeone.gh-proxy.org bad",
		"https://edgeone.gh-proxy.org\nfoo",
		"https://github.com",
		"https://api.github.com",
		"https://avatars.githubusercontent.com",
		"https://raw.githubusercontent.com",
		"https://.bad.example",
		"https://a..b.example",
		"https://[fe80::1%25en0]",
		"https://[fe80::1%25eth0]:8443",
		"https://github。com",
		"https://api.github。com",
		"https://\u212a.example",
	}
	for _, bad := range invalid {
		if got, err := SetGitHubMirror(bad); err == nil {
			t.Errorf("SetGitHubMirror(%q) succeeded with %q, expected error", bad, got)
		}
	}
	if got := GitHubMirror(); got != "https://edgeone.gh-proxy.org" {
		t.Fatalf("failed calls mutated active mirror to %q", got)
	}
}

func TestRewriteGitHubURLWith(t *testing.T) {
	const m = "https://edgeone.gh-proxy.org"
	cases := []struct {
		in   string
		want string
	}{
		{"https://api.github.com/search/repositories?q=x", m + "/https://api.github.com/search/repositories?q=x"},
		{"https://github.com/o/r/releases/download/v1/p.zip", m + "/https://github.com/o/r/releases/download/v1/p.zip"},
		{"https://codeload.github.com/o/r/zip/main", m + "/https://codeload.github.com/o/r/zip/main"},
		{"https://objects.githubusercontent.com/a/b", m + "/https://objects.githubusercontent.com/a/b"},
		{"https://release-assets.githubusercontent.com/a/b", m + "/https://release-assets.githubusercontent.com/a/b"},
		{"https://avatars.githubusercontent.com/u/1?v=4", m + "/https://avatars.githubusercontent.com/u/1?v=4"},
		// Already prefixed by the mirror: must not double-prefix.
		{m + "/https://github.com/o/r/releases/download/v1/p.zip", m + "/https://github.com/o/r/releases/download/v1/p.zip"},
		// Plaintext HTTP GitHub URL: must NOT be rewritten (so githubSend refuses it).
		{"http://github.com/o/r/releases/download/v1/p.zip", "http://github.com/o/r/releases/download/v1/p.zip"},
		// Non-GitHub host: left untouched.
		{"https://example.com/avatar.png", "https://example.com/avatar.png"},
	}
	for _, tc := range cases {
		if got := rewriteGitHubURLWith(tc.in, m); got != tc.want {
			t.Errorf("rewriteGitHubURLWith(%q) = %q, want %q", tc.in, got, tc.want)
		}
	}
}

func TestGitHubMirrorEndToEndNoTokenLeak(t *testing.T) {
	archive := goodArchive(t, "")
	zipName := "plugin-" + runtime.GOOS + "-" + runtime.GOARCH + ".zip"

	var (
		mu   sync.Mutex
		seen []struct{ path, auth string }
	)
	mirrorSrv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		seen = append(seen, struct{ path, auth string }{r.RequestURI, r.Header.Get("Authorization")})
		mu.Unlock()

		switch {
		case strings.HasPrefix(r.RequestURI, "/https://api.github.com/search/repositories"):
			fmt.Fprint(w, `{"total_count":3,"items":[{"full_name":"alice/mygo-music-demo","name":"mygo-music-demo","description":"Demo","html_url":"https://github.com/alice/mygo-music-demo","stargazers_count":9,"owner":{"login":"alice","avatar_url":"https://avatars.githubusercontent.com/u/42?v=4"}},{"full_name":"bob/mygo-music-cdn","name":"mygo-music-cdn","description":"CDN","html_url":"https://github.com/bob/mygo-music-cdn","stargazers_count":2,"owner":{"login":"bob","avatar_url":"https://cdn.mirror.example/avatar.png"}},{"full_name":"carol/mygo-music-http","name":"mygo-music-http","description":"HTTP","html_url":"https://github.com/carol/mygo-music-http","stargazers_count":1,"owner":{"login":"carol","avatar_url":"http://avatars.githubusercontent.com/u/9"}}]}`)
		case r.RequestURI == "/https://api.github.com/repos/alice/mygo-music-demo/releases/latest":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"tag_name":    "v1.2.3",
				"zipball_url": "https://api.github.com/repos/alice/mygo-music-demo/zipball/v1.2.3",
				"assets": []map[string]string{{
					"name":                 zipName,
					"browser_download_url": "https://github.com/alice/mygo-music-demo/releases/download/v1.2.3/" + zipName,
					"url":                  "https://api.github.com/repos/alice/mygo-music-demo/releases/assets/99",
				}},
			})
		case r.RequestURI == "/https://github.com/alice/mygo-music-demo/releases/download/v1.2.3/"+zipName:
			_, _ = w.Write(archive)
		case r.RequestURI == "/https://api.github.com/repos/alice/http-downgrade/releases/latest":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"tag_name":    "v1.0.0",
				"zipball_url": "http://github.com/alice/http-downgrade/zipball/v1.0.0",
			})
		case r.RequestURI == "/https://api.github.com/repos/alice/redirect-downgrade/releases/latest":
			http.Redirect(w, r, "http://evil.example.com/downgrade", http.StatusFound)
		case r.RequestURI == "/https://api.github.com/repos/alice/mirror-403/releases/latest":
			w.WriteHeader(http.StatusForbidden)
		case r.RequestURI == "/https://api.github.com/repos/alice/mirror-html/releases/latest":
			w.Header().Set("Content-Type", "text/html")
			fmt.Fprint(w, "<html>not api</html>")
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(mirrorSrv.Close)

	wasClient := installClient
	wasAPI := githubAPI
	wasToken := githubToken
	wasCatalog := officialCatalogURL
	installClient = &http.Client{
		Transport:     mirrorSrv.Client().Transport,
		CheckRedirect: checkGitHubInstallRedirect,
	}
	githubAPI = "https://api.github.com"
	officialCatalogURL = ""
	clearOfficialCatalogCache()
	githubToken = func() string { return "ghp_super_secret_env_token" }
	SetGitHubToken("ghp_super_secret_runtime_token")
	t.Cleanup(func() {
		installClient = wasClient
		githubAPI = wasAPI
		githubToken = wasToken
		officialCatalogURL = wasCatalog
		clearOfficialCatalogCache()
		SetGitHubToken("")
		_, _ = SetGitHubMirror("")
	})

	norm, err := SetGitHubMirror(mirrorSrv.URL + "/")
	if err != nil {
		t.Fatalf("SetGitHubMirror(mirrorSrv): %v", err)
	}
	if norm != mirrorSrv.URL {
		t.Fatalf("normalized = %q, want %q", norm, mirrorSrv.URL)
	}

	// 1. Community search routes through mirror, rewrites GitHub avatars, keeps HTTPS mirror CDN avatars, and drops plaintext HTTP avatars.
	page, err := Community("demo", 1)
	if err != nil {
		t.Fatalf("Community via mirror failed: %v", err)
	}
	if len(page.Listings) != 3 {
		t.Fatalf("expected 3 listings, got %d", len(page.Listings))
	}
	wantAvatar := mirrorSrv.URL + "/https://avatars.githubusercontent.com/u/42?v=4"
	if page.Listings[0].Avatar != wantAvatar {
		t.Errorf("avatar = %q, want %q", page.Listings[0].Avatar, wantAvatar)
	}
	if page.Listings[1].Avatar != "https://cdn.mirror.example/avatar.png" {
		t.Errorf("HTTPS CDN avatar should stay allowed, got %q", page.Listings[1].Avatar)
	}
	if page.Listings[2].Avatar != "" {
		t.Errorf("plaintext HTTP avatar should be dropped, got %q", page.Listings[2].Avatar)
	}
	if page.Listings[0].URL != "https://github.com/alice/mygo-music-demo" {
		t.Errorf("URL = %q, want canonical GitHub URL", page.Listings[0].URL)
	}

	// 2. Fetch downloads browser_download_url (NOT API asset endpoint) through mirror.
	p, err := Fetch("alice/mygo-music-demo", t.TempDir())
	if err != nil {
		t.Fatalf("Fetch via mirror failed: %v", err)
	}
	p.Discard()
	if p.Version != "v1.2.3" || p.Manifest.ID != "good" {
		t.Fatalf("unexpected pending plugin: %+v", p)
	}

	// 2b. Clearing mirror between Latest() and FetchRelease() keeps the snapshotted mirror and never leaks PAT.
	relSnap, err := Latest("alice/mygo-music-demo")
	if err != nil {
		t.Fatalf("Latest via mirror failed: %v", err)
	}
	if _, err := SetGitHubMirror(""); err != nil {
		t.Fatal(err)
	}
	pSnap, err := FetchRelease(relSnap, t.TempDir())
	if err != nil {
		t.Fatalf("FetchRelease with snapshotted mirror failed: %v", err)
	}
	pSnap.Discard()
	if _, err := SetGitHubMirror(mirrorSrv.URL); err != nil {
		t.Fatal(err)
	}

	// 3. CheckLatestVersionNoQuota routes through mirror (does NOT hit direct github.com).
	ver, err := CheckLatestVersionNoQuota("alice/mygo-music-demo")
	if err != nil || ver != "v1.2.3" {
		t.Fatalf("CheckLatestVersionNoQuota via mirror = (%q, %v), want (v1.2.3, nil)", ver, err)
	}

	// 4. Plaintext HTTP archive URL from mirror JSON MUST be rejected.
	if pBad, err := Fetch("alice/http-downgrade", t.TempDir()); err == nil {
		pBad.Discard()
		t.Fatalf("expected non-HTTPS download URL to be rejected")
	}

	// 5. HTTPS -> HTTP redirect downgrade from mirror MUST be rejected (while HTTPS CDN redirects stay allowed without credentials).
	if _, err := Latest("alice/redirect-downgrade"); err == nil {
		t.Fatalf("expected HTTP redirect downgrade from mirror to be rejected")
	}
	cdnReq, _ := http.NewRequestWithContext(withRequestMirror(t.Context(), mirrorSrv.URL), "GET", "https://cdn.gh-proxy.com/asset.zip", nil)
	cdnReq.Header.Set("Authorization", "Bearer leak")
	cdnReq.Header.Set("Cookie", "sid=1")
	viaReq, _ := http.NewRequest("GET", mirrorSrv.URL+"/https://github.com/a/b", nil)
	if err := checkGitHubInstallRedirect(cdnReq, []*http.Request{viaReq}); err != nil {
		t.Fatalf("HTTPS CDN redirect from mirror should be allowed: %v", err)
	}
	if cdnReq.Header.Get("Authorization") != "" || cdnReq.Header.Get("Cookie") != "" {
		t.Fatalf("credentials were not stripped on mirror CDN redirect")
	}

	// 5b. Mirror 403 and non-JSON HTML responses report clear mirror-specific errors.
	if _, err := Latest("alice/mirror-403"); err == nil || !strings.Contains(err.Error(), "mirror rejected") {
		t.Fatalf("expected mirror-403 error, got %v", err)
	}
	if _, err := Latest("alice/mirror-html"); err == nil || !strings.Contains(err.Error(), "invalid API response") {
		t.Fatalf("expected mirror-html error, got %v", err)
	}

	// 6. SECURITY INVARIANT: Authorization header MUST NEVER be sent to the mirror on any request!
	mu.Lock()
	defer mu.Unlock()
	if len(seen) < 4 {
		t.Fatalf("expected at least 4 mirror requests, got %d", len(seen))
	}
	for _, r := range seen {
		if r.auth != "" {
			t.Fatalf("SECURITY BREACH: Authorization %q leaked to mirror on %s", r.auth, r.path)
		}
		if strings.Contains(r.path, "/releases/assets/") {
			t.Fatalf("mirror mode should use browser_download_url, not private API asset URL: %s", r.path)
		}
	}
}

func TestGitHubMirrorConcurrentAccess(t *testing.T) {
	t.Cleanup(func() { _, _ = SetGitHubMirror("") })
	var wg sync.WaitGroup
	for i := range 8 {
		wg.Add(1)
		go func(id int) {
			defer wg.Done()
			for j := range 50 {
				if (id+j)%2 == 0 {
					_, _ = SetGitHubMirror("https://edgeone.gh-proxy.org")
				} else {
					_, _ = SetGitHubMirror("")
				}
				_ = rewriteGitHubURLWith("https://api.github.com/repos/a/b", GitHubMirror())
			}
		}(i)
	}
	wg.Wait()
}
