package plugin

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestOfficialCatalogParsingSearchPaginationAndFallback(t *testing.T) {
	var hits atomic.Int32
	var seenAuth string
	catalogSrv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		seenAuth = r.Header.Get("Authorization")
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		var b strings.Builder
		b.WriteString("<html><body>")
		for i := 1; i <= 35; i++ {
			fmt.Fprintf(&b, `<article><div class="plugin-card-head">`+
				`<img class="plugin-avatar" src="https://avatars.githubusercontent.com/u/%d?v=4&amp;s=80">`+
				`<div class="plugin-title"><h2>source-%02d</h2>`+
				`<a class="plugin-repo" href="https://github.com/org%d/mygo-music-source-%02d">org%d/mygo-music-source-%02d</a></div>`+
				`<span class="plugin-stars" aria-label="%d stars">%d</span></div>`+
				`<p class="platform-note">Plugin &amp; music source #%d</p></article>`,
				i, i, i, i, i, i, 100-i, 100-i, i)
		}
		b.WriteString("</body></html>")
		_, _ = w.Write([]byte(b.String()))
	}))
	t.Cleanup(catalogSrv.Close)

	wasClient := installClient
	wasAPI := githubAPI
	wasCatalog := officialCatalogURL
	wasToken := githubToken
	installClient = &http.Client{
		Transport:     catalogSrv.Client().Transport,
		CheckRedirect: checkGitHubInstallRedirect,
	}
	githubAPI = "https://api.github.com"
	officialCatalogURL = catalogSrv.URL + "/plugins"
	githubToken = func() string { return "ghp_must_not_reach_catalog" }
	clearOfficialCatalogCache()
	t.Cleanup(func() {
		installClient = wasClient
		githubAPI = wasAPI
		officialCatalogURL = wasCatalog
		githubToken = wasToken
		clearOfficialCatalogCache()
		_, _ = SetGitHubMirror("")
	})

	// Page 1 returns 30 entries with More=true and zero PAT sent.
	p1, err := Community("", 1)
	if err != nil {
		t.Fatalf("Community page 1: %v", err)
	}
	if len(p1.Listings) != CommunityPerPage || !p1.More {
		t.Fatalf("page 1: got len=%d more=%v", len(p1.Listings), p1.More)
	}
	if first := p1.Listings[0]; first.Repo != "org1/mygo-music-source-01" ||
		first.Name != "source-01" ||
		first.Owner != "org1" ||
		first.Stars != 99 ||
		first.Description != "Plugin & music source #1" ||
		first.Avatar != "https://avatars.githubusercontent.com/u/1?v=4&s=80" ||
		first.URL != "https://github.com/org1/mygo-music-source-01" {
		t.Fatalf("unexpected first listing: %+v", first)
	}
	if seenAuth != "" {
		t.Fatalf("PAT leaked to official catalog: %q", seenAuth)
	}

	// Page 2 and local search hit the in-memory cache (still only 1 HTTP request).
	p2, err := Community("", 2)
	if err != nil || len(p2.Listings) != 5 || p2.More {
		t.Fatalf("page 2: len=%d more=%v err=%v", len(p2.Listings), p2.More, err)
	}
	filtered, err := Community("source-33 #33", 1)
	if err != nil || len(filtered.Listings) != 1 || filtered.Listings[0].Name != "source-33" {
		t.Fatalf("search filter: %+v, err=%v", filtered, err)
	}
	if hits.Load() != 1 {
		t.Fatalf("expected 1 cached fetch of official catalog, got %d", hits.Load())
	}

	// Expire cache TTL and shut down server: stale cached listings must still be served.
	officialCatalogMu.Lock()
	officialCatalogFetched = officialCatalogFetched.Add(-2 * officialCatalogTTL)
	officialCatalogMu.Unlock()
	catalogSrv.Close()
	stalePage, err := Community("source-01", 1)
	if err != nil || len(stalePage.Listings) != 1 || stalePage.Listings[0].Name != "source-01" {
		t.Fatalf("expected stale catalog fallback after refresh failure, got %+v err=%v", stalePage, err)
	}
}

func TestZeroAPIFileOnlyMirrorsResolveAllRepoTypes(t *testing.T) {
	archive := goodArchive(t, "owner-repo-main/")
	zipName := "plugin-" + runtime.GOOS + "-" + runtime.GOARCH + ".zip"
	const commitSHA = "87b97fd99a8453c56af5a768ce48a3454305f869"

	var (
		mu       sync.Mutex
		seenURIs []string
	)
	// Simulates strict file-only China mirrors (ghfast.top, wget.la, eogh, glowp):
	// EVERY api.github.com request returns 403 Invalid input!
	fileMirror := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		seenURIs = append(seenURIs, r.Method+" "+r.RequestURI)
		mu.Unlock()
		if r.Header.Get("Authorization") != "" {
			t.Errorf("Authorization leaked to file-only mirror on %s", r.RequestURI)
		}
		if strings.Contains(r.RequestURI, "api.github.com") {
			http.Error(w, "Invalid input.", http.StatusForbidden)
			return
		}
		switch r.RequestURI {
		// 1. 302 Location proxy + expanded_assets .zip (ghfast.top / eogh behavior)
		case "/https://github.com/alice/with-asset/releases/latest":
			w.Header().Set("Location", "/https://github.com/alice/with-asset/releases/tag/v1.4.0")
			w.WriteHeader(http.StatusFound)
		case "/https://github.com/alice/with-asset/releases/expanded_assets/v1.4.0":
			fmt.Fprintf(w, `<ul><li><a href="/alice/with-asset/releases/download/v1.4.0/%s">%s</a></li></ul>`, zipName, zipName)
		case "/https://github.com/alice/with-asset/releases/download/v1.4.0/" + zipName:
			_, _ = w.Write(archive)

		// 2. 200 server-followed HTML proxy + source tag archive (hub.glowp.xyz behavior)
		case "/https://github.com/alice/html-tag/releases/latest":
			w.WriteHeader(http.StatusOK)
			if r.Method == "GET" {
				fmt.Fprint(w, `<html><link rel="canonical" href="https://github.com/alice/html-tag/releases/tag/v2.0.1"></html>`)
			}
		case "/https://github.com/alice/html-tag/releases/expanded_assets/v2.0.1":
			fmt.Fprint(w, `<ul><li>source only</li></ul>`)
		case "/https://github.com/alice/html-tag/archive/refs/tags/v2.0.1.zip":
			_, _ = w.Write(archive)

		// 3. Blocked /releases/latest + git info/refs semver tags (wget.la behavior)
		case "/https://github.com/alice/git-tags/releases/latest":
			http.Error(w, "Invalid input.", http.StatusForbidden)
		case "/https://github.com/alice/git-tags.git/info/refs?service=git-upload-pack":
			fmt.Fprintf(w, "001e# service=git-upload-pack\n00000100%s HEAD\x00multi_ack\n003f%s refs/tags/v1.0.0\n003f%s refs/tags/v1.2.0\n003f%s refs/tags/v1.2.0^{}\n", commitSHA, commitSHA, commitSHA, commitSHA)
		case "/https://github.com/alice/git-tags/releases/expanded_assets/v1.2.0":
			http.Error(w, "Invalid input.", http.StatusForbidden)
		case "/https://github.com/alice/git-tags/archive/refs/tags/v1.2.0.zip":
			_, _ = w.Write(archive)

		// 4. Commit-only repo with no releases or tags
		case "/https://github.com/alice/commit-only/releases/latest":
			w.WriteHeader(http.StatusNotFound)
		case "/https://github.com/alice/commit-only.git/info/refs?service=git-upload-pack":
			fmt.Fprintf(w, "001e# service=git-upload-pack\n00000100%s HEAD\x00multi_ack\n003f%s refs/heads/main\n", commitSHA, commitSHA)
		case "/https://github.com/alice/commit-only/archive/" + commitSHA + ".zip":
			_, _ = w.Write(archive)

		// 5. Repo with semver git tag v1.9.0 but NO GitHub Release (302 -> /releases without /tag/)
		// Must stay on HEAD SHA[:12] so CheckLatestVersionNoQuota matches Latest() with zero false updates!
		case "/https://github.com/alice/tag-no-release/releases/latest":
			w.Header().Set("Location", "/https://github.com/alice/tag-no-release/releases")
			w.WriteHeader(http.StatusFound)
		case "/https://github.com/alice/tag-no-release.git/info/refs?service=git-upload-pack":
			fmt.Fprintf(w, "001e# service=git-upload-pack\n00000100%s HEAD\x00multi_ack\n003f%s refs/tags/v1.9.0\n", commitSHA, commitSHA)
		case "/https://github.com/alice/tag-no-release/archive/" + commitSHA + ".zip":
			_, _ = w.Write(archive)

		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(fileMirror.Close)

	wasClient := installClient
	wasAPI := githubAPI
	installClient = &http.Client{
		Transport:     fileMirror.Client().Transport,
		CheckRedirect: checkGitHubInstallRedirect,
	}
	githubAPI = "https://api.github.com"
	SetGitHubToken("ghp_must_stay_off_mirror")
	t.Cleanup(func() {
		installClient = wasClient
		githubAPI = wasAPI
		SetGitHubToken("")
		_, _ = SetGitHubMirror("")
	})

	if _, err := SetGitHubMirror(fileMirror.URL); err != nil {
		t.Fatal(err)
	}

	cases := []struct {
		repo    string
		wantVer string
	}{
		{"alice/with-asset", "v1.4.0"},
		{"alice/html-tag", "v2.0.1"},
		{"alice/git-tags", "v1.2.0"},
		{"alice/commit-only", commitSHA[:12]},
		{"alice/tag-no-release", commitSHA[:12]},
	}
	for _, tc := range cases {
		p, err := Fetch(tc.repo, t.TempDir())
		if err != nil {
			t.Fatalf("Fetch(%s) via file-only mirror failed: %v", tc.repo, err)
		}
		p.Discard()
		if p.Version != tc.wantVer || p.Manifest.ID != "good" {
			t.Errorf("Fetch(%s): got ver=%q id=%q, want ver=%q id=good", tc.repo, p.Version, p.Manifest.ID, tc.wantVer)
		}
		ver, err := CheckLatestVersionNoQuota(tc.repo)
		if err != nil || ver != tc.wantVer {
			t.Errorf("CheckLatestVersionNoQuota(%s) = (%q, %v), want (%q, nil)", tc.repo, ver, err, tc.wantVer)
		}
	}

	mu.Lock()
	defer mu.Unlock()
	for _, u := range seenURIs {
		if strings.Contains(u, "api.github.com") {
			t.Fatalf("file-only mirror flow unexpectedly called api.github.com: %s", u)
		}
	}
}

func TestOfficialCatalogDiskPersistenceETagSWRAndForceRefresh(t *testing.T) {
	var hits atomic.Int32
	var seenIfNoneMatch atomic.Value
	var version atomic.Int32
	version.Store(1)

	makeDoc := func(v int32) string {
		return fmt.Sprintf(
			`<html><body><article><div class="plugin-card-head">`+
				`<img class="plugin-avatar" src="https://avatars.githubusercontent.com/u/1?v=4">`+
				`<div class="plugin-title"><h2>demo-v%d</h2>`+
				`<a class="plugin-repo" href="https://github.com/org/mygo-music-demo">org/mygo-music-demo</a></div>`+
				`<span class="plugin-stars" aria-label="%d stars">%d</span></div>`+
				`<p class="platform-note">Version %d</p></article></body></html>`,
			v, 10*v, 10*v, v,
		)
	}

	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		inm := r.Header.Get("If-None-Match")
		seenIfNoneMatch.Store(inm)
		v := version.Load()
		etag := fmt.Sprintf(`"v%d"`, v)
		if inm == etag {
			w.Header().Set("ETag", etag)
			w.WriteHeader(http.StatusNotModified)
			return
		}
		w.Header().Set("ETag", etag)
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_, _ = w.Write([]byte(makeDoc(v)))
	}))
	t.Cleanup(srv.Close)

	wasClient := installClient
	wasAPI := githubAPI
	wasCatalog := officialCatalogURL
	installClient = &http.Client{
		Transport:     srv.Client().Transport,
		CheckRedirect: checkGitHubInstallRedirect,
	}
	githubAPI = "https://api.github.com"
	officialCatalogURL = srv.URL + "/plugins/"
	cacheDir := t.TempDir()
	SetCatalogCacheDir(cacheDir)
	clearOfficialCatalogCache()
	t.Cleanup(func() {
		installClient = wasClient
		githubAPI = wasAPI
		officialCatalogURL = wasCatalog
		SetCatalogCacheDir("")
		clearOfficialCatalogCache()
	})

	// 1. Cold fetch populates memory + disk cache with ETag "v1".
	p1, err := Community("", 1)
	if err != nil || len(p1.Listings) != 1 || p1.Listings[0].Name != "demo-v1" {
		t.Fatalf("cold fetch: %+v err=%v", p1, err)
	}
	if hits.Load() != 1 {
		t.Fatalf("expected 1 fetch, got %d", hits.Load())
	}

	// 2. Simulated cold restart (clear memory cache): served straight from disk (0 network).
	clearOfficialCatalogCache()
	p2, err := Community("", 1)
	if err != nil || len(p2.Listings) != 1 || p2.Listings[0].Name != "demo-v1" {
		t.Fatalf("disk hydrate: %+v err=%v", p2, err)
	}
	if hits.Load() != 1 {
		t.Fatalf("expected disk hydrate without HTTP request, got %d hits", hits.Load())
	}

	// 3. Force refresh with unchanged ETag receives 304 Not Modified and keeps cached listings.
	p3, err := CommunityRefresh("", 1)
	if err != nil || len(p3.Listings) != 1 || p3.Listings[0].Name != "demo-v1" {
		t.Fatalf("304 force refresh: %+v err=%v", p3, err)
	}
	if got, _ := seenIfNoneMatch.Load().(string); got != `"v1"` {
		t.Fatalf("expected If-None-Match \"v1\", got %q", got)
	}
	if hits.Load() != 2 {
		t.Fatalf("expected 2 total hits after 304 refresh, got %d", hits.Load())
	}

	// 4. Stale-While-Revalidate: expire TTL, bump upstream to v2; Community returns v1 immediately
	// while revalidating to v2 in the background.
	version.Store(2)
	officialCatalogMu.Lock()
	officialCatalogFetched = officialCatalogFetched.Add(-2 * officialCatalogTTL)
	officialCatalogMu.Unlock()

	pStale, err := Community("", 1)
	if err != nil || len(pStale.Listings) != 1 || pStale.Listings[0].Name != "demo-v1" {
		t.Fatalf("SWR immediate stale response: %+v err=%v", pStale, err)
	}

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		pFresh, err := Community("", 1)
		if err == nil && len(pFresh.Listings) == 1 && pFresh.Listings[0].Name == "demo-v2" {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	pAfter, err := Community("", 1)
	if err != nil || len(pAfter.Listings) != 1 || pAfter.Listings[0].Name != "demo-v2" {
		t.Fatalf("expected SWR background refresh to populate demo-v2, got %+v err=%v", pAfter, err)
	}

	// 5. Force refresh picks up v3 synchronously.
	version.Store(3)
	pForce, err := CommunityRefresh("", 1)
	if err != nil || len(pForce.Listings) != 1 || pForce.Listings[0].Name != "demo-v3" {
		t.Fatalf("force refresh v3: %+v err=%v", pForce, err)
	}

	// 6. Concurrent cold callers coalesce to a single HTTP fetch.
	clearOfficialCatalogCache()
	SetCatalogCacheDir("")
	hits.Store(0)
	var wg sync.WaitGroup
	errs := make(chan error, 5)
	for i := 0; i < 5; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			pg, e := Community("", 1)
			if e != nil {
				errs <- e
				return
			}
			if len(pg.Listings) != 1 || pg.Listings[0].Name != "demo-v3" {
				errs <- fmt.Errorf("unexpected coalesced listing: %+v", pg.Listings)
			}
		}()
	}
	wg.Wait()
	close(errs)
	for e := range errs {
		t.Fatalf("concurrent cold fetch error: %v", e)
	}
	if hits.Load() != 1 {
		t.Fatalf("expected 5 concurrent cold fetches to coalesce to 1 HTTP hit, got %d", hits.Load())
	}

	// 7. Force refresh propagates network errors instead of masking them with stale cache.
	srv.Close()
	if _, err := CommunityRefresh("", 1); err == nil {
		t.Fatalf("expected CommunityRefresh to return an error when server is down")
	}
}
