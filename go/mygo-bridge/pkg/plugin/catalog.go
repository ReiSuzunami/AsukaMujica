package plugin

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"html"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

// officialCatalogURL is upstream MyGoMusic's official web plugin directory,
// updated from GitHub and served via CDN without consuming GitHub API quota.
// Uses the canonical trailing slash to avoid a 307 redirect round-trip.
// Tests may replace it.
var officialCatalogURL = "https://music.egoist.dev/plugins/"

const (
	officialCatalogTTL      = 30 * time.Minute
	officialCatalogMaxStale = 30 * 24 * time.Hour
	officialCatalogTimeout  = 15 * time.Second
	officialCatalogMaxBytes = 4 << 20
	officialCatalogFileName = "official_catalog_cache.json"
)

type catalogDiskCache struct {
	Source    string    `json:"source"`
	ETag      string    `json:"etag,omitempty"`
	FetchedAt int64     `json:"fetchedAt"`
	Listings  []Listing `json:"listings"`
}

var (
	officialCatalogMu         sync.Mutex
	officialCatalogFetchMu    sync.Mutex
	officialCatalogCached     []Listing
	officialCatalogFetched    time.Time
	officialCatalogSource     string
	officialCatalogETag       string
	officialCatalogCacheDir   string
	officialCatalogDiskLoaded bool
	officialCatalogRefreshing bool
	officialCatalogGen        uint64
)

var (
	reCatalogRepo   = regexp.MustCompile(`class="plugin-repo"[^>]*href="https://github\.com/([^"]+)"`)
	reCatalogName   = regexp.MustCompile(`<h2>([^<]+)</h2>`)
	reCatalogAvatar = regexp.MustCompile(`class="plugin-avatar"[^>]*src="([^"]+)"`)
	reCatalogStars  = regexp.MustCompile(`class="plugin-stars"[^>]*aria-label="(\d+)\s+stars?"`)
	reCatalogDesc   = regexp.MustCompile(`<p\s+class="platform-note">([^<]*)</p>`)
)

// SetCatalogCacheDir configures the persistent directory used to store the
// official community directory cache across cold starts. Empty disables disk persistence.
func SetCatalogCacheDir(dir string) {
	officialCatalogMu.Lock()
	if officialCatalogCacheDir != dir {
		officialCatalogCacheDir = dir
		officialCatalogDiskLoaded = false
	}
	officialCatalogMu.Unlock()
}

func clearOfficialCatalogCache() {
	officialCatalogMu.Lock()
	officialCatalogGen++
	officialCatalogCached = nil
	officialCatalogFetched = time.Time{}
	officialCatalogSource = ""
	officialCatalogETag = ""
	officialCatalogDiskLoaded = false
	officialCatalogRefreshing = false
	officialCatalogMu.Unlock()
}

func cloneListings(src []Listing) []Listing {
	out := make([]Listing, len(src))
	copy(out, src)
	return out
}

func hydrateOfficialCatalogLocked(url string) {
	if officialCatalogDiskLoaded || officialCatalogCacheDir == "" {
		return
	}
	officialCatalogDiskLoaded = true
	raw, err := os.ReadFile(filepath.Join(officialCatalogCacheDir, officialCatalogFileName))
	if err != nil {
		return
	}
	var disk catalogDiskCache
	if err := json.Unmarshal(raw, &disk); err != nil {
		return
	}
	if disk.Source != url || len(disk.Listings) == 0 || disk.FetchedAt <= 0 {
		return
	}
	fetched := time.Unix(disk.FetchedAt, 0)
	if time.Since(fetched) > officialCatalogMaxStale {
		return
	}
	officialCatalogCached = cloneListings(disk.Listings)
	officialCatalogFetched = fetched
	officialCatalogSource = disk.Source
	officialCatalogETag = disk.ETag
}

func writeOfficialCatalogDisk(cacheDir string, entry catalogDiskCache) {
	if cacheDir == "" || len(entry.Listings) == 0 {
		return
	}
	if err := os.MkdirAll(cacheDir, 0o700); err != nil {
		return
	}
	raw, err := json.Marshal(entry)
	if err != nil {
		return
	}
	f, err := os.CreateTemp(cacheDir, "official_catalog_*.tmp")
	if err != nil {
		return
	}
	tmp := f.Name()
	if err := f.Chmod(0o600); err != nil {
		_ = f.Close()
		_ = os.Remove(tmp)
		return
	}
	if _, err := f.Write(raw); err != nil {
		_ = f.Close()
		_ = os.Remove(tmp)
		return
	}
	if err := f.Close(); err != nil {
		_ = os.Remove(tmp)
		return
	}
	dst := filepath.Join(cacheDir, officialCatalogFileName)
	if err := os.Rename(tmp, dst); err != nil {
		_ = os.Remove(tmp)
	}
}

func loadOfficialCatalog(forceRefresh bool) ([]Listing, error) {
	url := officialCatalogURL
	if url == "" {
		return nil, errors.New("official catalog disabled")
	}

	officialCatalogMu.Lock()
	hydrateOfficialCatalogLocked(url)
	var stale []Listing
	var etag string
	var cacheDir = officialCatalogCacheDir
	var gen = officialCatalogGen
	var client = installClient

	if officialCatalogSource == url && len(officialCatalogCached) > 0 {
		etag = officialCatalogETag
		age := time.Since(officialCatalogFetched)
		if !forceRefresh && age < officialCatalogTTL {
			out := cloneListings(officialCatalogCached)
			officialCatalogMu.Unlock()
			return out, nil
		}
		stale = cloneListings(officialCatalogCached)
		// Stale-While-Revalidate: serve cached listings immediately while refreshing
		// once in the background (deduplicated, bounded by officialCatalogMaxStale).
		if !forceRefresh && age < officialCatalogMaxStale {
			if !officialCatalogRefreshing {
				officialCatalogRefreshing = true
				go revalidateOfficialCatalog(url, etag, cacheDir, gen, client, stale)
			}
			officialCatalogMu.Unlock()
			return stale, nil
		}
	}
	officialCatalogMu.Unlock()

	return fetchOfficialCatalog(url, etag, cacheDir, gen, client, stale, forceRefresh)
}

func revalidateOfficialCatalog(url, etag, cacheDir string, gen uint64, client *http.Client, fallback []Listing) {
	defer func() {
		officialCatalogMu.Lock()
		if officialCatalogGen == gen {
			officialCatalogRefreshing = false
		}
		officialCatalogMu.Unlock()
	}()
	_, _ = fetchOfficialCatalog(url, etag, cacheDir, gen, client, fallback, false)
}

func catalogFallbackOrErr(stale []Listing, forceRefresh bool, err error) ([]Listing, error) {
	if !forceRefresh && len(stale) > 0 {
		return stale, nil
	}
	return nil, err
}

func fetchOfficialCatalog(url, etag, cacheDir string, gen uint64, client *http.Client, stale []Listing, forceRefresh bool) ([]Listing, error) {
	// Serialize network revalidations and disk writes per process so a slower SWR
	// 304 response can never overwrite a newer 200 force-refresh body or validator.
	officialCatalogFetchMu.Lock()
	defer officialCatalogFetchMu.Unlock()

	officialCatalogMu.Lock()
	if officialCatalogGen == gen && officialCatalogSource == url && len(officialCatalogCached) > 0 {
		if !forceRefresh && time.Since(officialCatalogFetched) < officialCatalogTTL {
			out := cloneListings(officialCatalogCached)
			officialCatalogMu.Unlock()
			return out, nil
		}
		etag = officialCatalogETag
		stale = cloneListings(officialCatalogCached)
	}
	officialCatalogMu.Unlock()

	ctx, cancel := context.WithTimeout(context.Background(), officialCatalogTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, "GET", url, nil)
	if err != nil {
		return catalogFallbackOrErr(stale, forceRefresh, err)
	}
	req.Header.Set("User-Agent", "mygo-music")
	req.Header.Set("Accept", "text/html,application/xhtml+xml")
	if etag != "" {
		req.Header.Set("If-None-Match", etag)
	}

	res, err := client.Do(req)
	if err != nil {
		return catalogFallbackOrErr(stale, forceRefresh, err)
	}
	defer res.Body.Close()

	if res.StatusCode == http.StatusNotModified && len(stale) > 0 {
		now := time.Now()
		newETag := strings.TrimSpace(res.Header.Get("ETag"))
		if newETag == "" {
			newETag = etag
		}
		var commitListings []Listing
		officialCatalogMu.Lock()
		if officialCatalogGen == gen && officialCatalogSource == url && officialCatalogETag == etag && len(officialCatalogCached) > 0 {
			officialCatalogFetched = now
			officialCatalogETag = newETag
			commitListings = cloneListings(officialCatalogCached)
		}
		officialCatalogMu.Unlock()
		if len(commitListings) > 0 {
			writeOfficialCatalogDisk(cacheDir, catalogDiskCache{
				Source:    url,
				ETag:      newETag,
				FetchedAt: now.Unix(),
				Listings:  commitListings,
			})
			return commitListings, nil
		}
		return stale, nil
	}

	if res.StatusCode != http.StatusOK {
		return catalogFallbackOrErr(stale, forceRefresh, fmt.Errorf("official plugin catalog answered %s", res.Status))
	}
	body, err := io.ReadAll(io.LimitReader(res.Body, officialCatalogMaxBytes))
	if err != nil {
		return catalogFallbackOrErr(stale, forceRefresh, err)
	}
	listings := parseOfficialCatalogHTML(string(body))
	if len(listings) == 0 {
		return catalogFallbackOrErr(stale, forceRefresh, errors.New("official plugin catalog returned no plugins"))
	}

	now := time.Now()
	newETag := strings.TrimSpace(res.Header.Get("ETag"))
	officialCatalogMu.Lock()
	if officialCatalogGen == gen {
		officialCatalogCached = cloneListings(listings)
		officialCatalogFetched = now
		officialCatalogSource = url
		officialCatalogETag = newETag
		officialCatalogDiskLoaded = true
	}
	officialCatalogMu.Unlock()

	writeOfficialCatalogDisk(cacheDir, catalogDiskCache{
		Source:    url,
		ETag:      newETag,
		FetchedAt: now.Unix(),
		Listings:  listings,
	})
	return listings, nil
}

func parseOfficialCatalogHTML(doc string) []Listing {
	const marker = `<div class="plugin-card-head">`
	parts := strings.Split(doc, marker)
	if len(parts) <= 1 {
		return nil
	}
	out := make([]Listing, 0, len(parts)-1)
	seen := make(map[string]struct{}, len(parts)-1)
	for _, chunk := range parts[1:] {
		if end := strings.Index(chunk, `</article>`); end >= 0 {
			chunk = chunk[:end]
		}
		mRepo := reCatalogRepo.FindStringSubmatch(chunk)
		if len(mRepo) < 2 {
			continue
		}
		repo := strings.TrimSpace(html.UnescapeString(mRepo[1]))
		if !repoName.MatchString(repo) {
			continue
		}
		key := strings.ToLower(repo)
		if _, dup := seen[key]; dup {
			continue
		}
		seen[key] = struct{}{}

		owner, shortRepo, _ := strings.Cut(repo, "/")
		name := ShortName(shortRepo)
		if mName := reCatalogName.FindStringSubmatch(chunk); len(mName) >= 2 {
			if n := strings.TrimSpace(html.UnescapeString(mName[1])); n != "" {
				name = n
			}
		}
		avatar := ""
		if mAvatar := reCatalogAvatar.FindStringSubmatch(chunk); len(mAvatar) >= 2 {
			avatar = strings.TrimSpace(html.UnescapeString(mAvatar[1]))
		}
		stars := 0
		if mStars := reCatalogStars.FindStringSubmatch(chunk); len(mStars) >= 2 {
			stars, _ = strconv.Atoi(mStars[1])
		}
		desc := ""
		if mDesc := reCatalogDesc.FindStringSubmatch(chunk); len(mDesc) >= 2 {
			desc = strings.TrimSpace(html.UnescapeString(mDesc[1]))
		}
		out = append(out, Listing{
			Repo:        repo,
			Name:        name,
			Owner:       owner,
			Avatar:      avatar,
			Description: desc,
			URL:         "https://github.com/" + repo,
			Stars:       stars,
		})
	}
	return out
}

func communityFromOfficialCatalog(query string, page int, mirror string, forceRefresh bool) (*CommunityPage, error) {
	all, err := loadOfficialCatalog(forceRefresh)
	if err != nil {
		return nil, err
	}
	terms := strings.Fields(strings.ToLower(strings.TrimSpace(query)))
	filtered := make([]Listing, 0, len(all))
	for _, item := range all {
		if len(terms) > 0 && !listingMatchesTerms(item, terms) {
			continue
		}
		item.Avatar = sanitizeCommunityAvatarWith(item.Avatar, mirror)
		filtered = append(filtered, item)
	}
	p := max(page, 1)
	start := (p - 1) * CommunityPerPage
	if start >= len(filtered) {
		return &CommunityPage{Listings: []Listing{}, More: false}, nil
	}
	end := min(start+CommunityPerPage, len(filtered))
	return &CommunityPage{
		Listings: filtered[start:end],
		More:     end < len(filtered),
	}, nil
}

func listingMatchesTerms(l Listing, terms []string) bool {
	haystack := strings.ToLower(l.Name + " " + l.Repo + " " + l.Owner + " " + l.Description)
	for _, term := range terms {
		if !strings.Contains(haystack, term) {
			return false
		}
	}
	return true
}
