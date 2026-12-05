package plugin

import (
	"context"
	"errors"
	"fmt"
	"html"
	"io"
	"net/http"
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
	officialCatalogTTL      = 5 * time.Minute
	officialCatalogTimeout  = 15 * time.Second
	officialCatalogMaxBytes = 4 << 20
)

var (
	officialCatalogMu      sync.Mutex
	officialCatalogCached  []Listing
	officialCatalogFetched time.Time
	officialCatalogSource  string
)

var (
	reCatalogRepo   = regexp.MustCompile(`class="plugin-repo"[^>]*href="https://github\.com/([^"]+)"`)
	reCatalogName   = regexp.MustCompile(`<h2>([^<]+)</h2>`)
	reCatalogAvatar = regexp.MustCompile(`class="plugin-avatar"[^>]*src="([^"]+)"`)
	reCatalogStars  = regexp.MustCompile(`class="plugin-stars"[^>]*aria-label="(\d+)\s+stars?"`)
	reCatalogDesc   = regexp.MustCompile(`<p\s+class="platform-note">([^<]*)</p>`)
)

func clearOfficialCatalogCache() {
	officialCatalogMu.Lock()
	officialCatalogCached = nil
	officialCatalogFetched = time.Time{}
	officialCatalogSource = ""
	officialCatalogMu.Unlock()
}

func loadOfficialCatalog() ([]Listing, error) {
	url := officialCatalogURL
	if url == "" {
		return nil, errors.New("official catalog disabled")
	}

	officialCatalogMu.Lock()
	var stale []Listing
	if officialCatalogSource == url && len(officialCatalogCached) > 0 {
		if time.Since(officialCatalogFetched) < officialCatalogTTL {
			out := make([]Listing, len(officialCatalogCached))
			copy(out, officialCatalogCached)
			officialCatalogMu.Unlock()
			return out, nil
		}
		stale = make([]Listing, len(officialCatalogCached))
		copy(stale, officialCatalogCached)
	}
	officialCatalogMu.Unlock()

	ctx, cancel := context.WithTimeout(context.Background(), officialCatalogTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, "GET", url, nil)
	if err != nil {
		if len(stale) > 0 {
			return stale, nil
		}
		return nil, err
	}
	req.Header.Set("User-Agent", "mygo-music")
	req.Header.Set("Accept", "text/html,application/xhtml+xml")

	res, err := installClient.Do(req)
	if err != nil {
		if len(stale) > 0 {
			return stale, nil
		}
		return nil, err
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		if len(stale) > 0 {
			return stale, nil
		}
		return nil, fmt.Errorf("official plugin catalog answered %s", res.Status)
	}
	body, err := io.ReadAll(io.LimitReader(res.Body, officialCatalogMaxBytes))
	if err != nil {
		if len(stale) > 0 {
			return stale, nil
		}
		return nil, err
	}
	listings := parseOfficialCatalogHTML(string(body))
	if len(listings) == 0 {
		if len(stale) > 0 {
			return stale, nil
		}
		return nil, errors.New("official plugin catalog returned no plugins")
	}

	officialCatalogMu.Lock()
	officialCatalogCached = make([]Listing, len(listings))
	copy(officialCatalogCached, listings)
	officialCatalogFetched = time.Now()
	officialCatalogSource = url
	officialCatalogMu.Unlock()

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

func communityFromOfficialCatalog(query string, page int, mirror string) (*CommunityPage, error) {
	all, err := loadOfficialCatalog()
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
