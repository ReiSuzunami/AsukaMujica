package plugin

import (
	"bufio"
	"context"
	"html"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"runtime"
	"strings"
	"time"
)

func noRedirectProbeClient() *http.Client {
	tr := http.RoundTripper(sharedTransport)
	if installClient != nil && installClient.Transport != nil {
		tr = installClient.Transport
	}
	return &http.Client{
		Timeout:   15 * time.Second,
		Transport: tr,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
}

const maxWebProbeBytes = 512 << 10

var (
	reExpandedZipHref = regexp.MustCompile(`href="(/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/releases/download/[^"]+\.zip)"`)
)

// extractReleaseTagFromLocation extracts the decoded tag name from a GitHub
// /releases/tag/<tag> redirect target or URL.
func extractReleaseTagFromLocation(loc string) string {
	const marker = "/releases/tag/"
	idx := strings.Index(loc, marker)
	if idx < 0 {
		return ""
	}
	tag := strings.TrimSpace(loc[idx+len(marker):])
	if cut := strings.IndexAny(tag, "?#\"'<> \t\r\n"); cut >= 0 {
		tag = tag[:cut]
	}
	tag = strings.TrimSuffix(tag, "/")
	if tag == "" || strings.Contains(tag, "/") {
		return ""
	}
	if decoded, err := url.PathUnescape(tag); err == nil && decoded != "" {
		tag = decoded
	}
	return tag
}

type releaseProbeStatus int

const (
	releaseProbeInconclusive releaseProbeStatus = iota
	releaseTagFound
	releaseConfirmedAbsent
)

// probeReleaseTagWithMirror resolves a repository's latest release tag via
// github.com/<repo>/releases/latest without hitting api.github.com. It
// distinguishes three outcomes:
//   - releaseTagFound: exact tag from 302 /releases/tag/<tag> or 200 HTML
//   - releaseConfirmedAbsent: GitHub explicitly answered 404 or redirected to
//     /releases without /tag/ (repo has no releases — must use HEAD commit SHA,
//     never an unattached git tag!)
//   - releaseProbeInconclusive: proxy blocked or returned unusable response
func probeReleaseTagWithMirror(repo, mirror string) (string, releaseProbeStatus) {
	rawURL := "https://github.com/" + repo + "/releases/latest"
	targetURL := rewriteGitHubURLWith(rawURL, mirror)
	req, err := http.NewRequestWithContext(withRequestMirror(context.Background(), mirror), "HEAD", targetURL, nil)
	if err != nil {
		return "", releaseProbeInconclusive
	}
	req.Header.Set("User-Agent", "mygo-music")
	res, err := noRedirectProbeClient().Do(req)
	if err != nil {
		return "", releaseProbeInconclusive
	}
	res.Body.Close()

	if res.StatusCode == http.StatusFound || res.StatusCode == http.StatusMovedPermanently {
		loc := res.Header.Get("Location")
		if tag := extractReleaseTagFromLocation(loc); tag != "" {
			return tag, releaseTagFound
		}
		if strings.Contains(strings.ToLower(loc), "/"+strings.ToLower(repo)+"/releases") {
			return "", releaseConfirmedAbsent
		}
		return "", releaseProbeInconclusive
	}
	if res.StatusCode == http.StatusNotFound {
		return "", releaseConfirmedAbsent
	}
	// Some mirrors follow GitHub's 302 server-side and return 200 HTML for the
	// release page; do a bounded GET and extract /<repo>/releases/tag/<tag>.
	if res.StatusCode != http.StatusOK {
		return "", releaseProbeInconclusive
	}
	getReq, err := http.NewRequestWithContext(withRequestMirror(context.Background(), mirror), "GET", targetURL, nil)
	if err != nil {
		return "", releaseProbeInconclusive
	}
	getReq.Header.Set("User-Agent", "mygo-music")
	getRes, err := noRedirectProbeClient().Do(getReq)
	if err != nil {
		return "", releaseProbeInconclusive
	}
	defer getRes.Body.Close()
	if getRes.StatusCode != http.StatusOK {
		return "", releaseProbeInconclusive
	}
	body, err := io.ReadAll(io.LimitReader(getRes.Body, maxWebProbeBytes))
	if err != nil || len(body) == 0 {
		return "", releaseProbeInconclusive
	}
	needle := "/" + strings.ToLower(repo) + "/releases/tag/"
	lower := strings.ToLower(string(body))
	if idx := strings.Index(lower, needle); idx >= 0 {
		// Slice from the original body to preserve exact tag casing.
		if tag := extractReleaseTagFromLocation(string(body[idx:])); tag != "" {
			return tag, releaseTagFound
		}
	}
	return "", releaseProbeInconclusive
}

// probeExpandedAssetsWithMirror fetches github.com/<repo>/releases/expanded_assets/<tag>
// (through mirror when active) and chooses the matching platform or universal .zip asset.
func probeExpandedAssetsWithMirror(repo, tag, mirror string) string {
	rawURL := "https://github.com/" + repo + "/releases/expanded_assets/" + url.PathEscape(tag)
	res, err := githubSendWithMirror(rawURL, "text/html", mirror)
	if err != nil {
		return ""
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return ""
	}
	body, err := io.ReadAll(io.LimitReader(res.Body, maxWebProbeBytes))
	if err != nil {
		return ""
	}
	prefix := "/" + strings.ToLower(repo) + "/releases/download/"
	var hrefs []string
	var names []string
	for _, m := range reExpandedZipHref.FindAllStringSubmatch(string(body), -1) {
		if len(m) < 2 {
			continue
		}
		href := html.UnescapeString(m[1])
		if !strings.HasPrefix(strings.ToLower(href), prefix) {
			continue
		}
		lastSlash := strings.LastIndexByte(href, '/')
		if lastSlash < 0 || lastSlash+1 >= len(href) {
			continue
		}
		name := href[lastSlash+1:]
		if unesc, err := url.PathUnescape(name); err == nil && unesc != "" {
			name = unesc
		}
		hrefs = append(hrefs, href)
		names = append(names, name)
	}
	if at := pickAsset(names, runtime.GOOS, runtime.GOARCH); at >= 0 {
		return "https://github.com" + hrefs[at]
	}
	return ""
}

type gitRefProbe struct {
	headSHA   string
	latestTag string
}

// probeGitRefsWithMirror fetches github.com/<repo>.git/info/refs?service=git-upload-pack
// (supported by virtually all file-only GitHub mirrors) and extracts the default
// branch HEAD SHA plus the highest semantic version tag if any exist.
func probeGitRefsWithMirror(repo, mirror string) (gitRefProbe, bool) {
	rawURL := "https://github.com/" + repo + ".git/info/refs?service=git-upload-pack"
	targetURL := rewriteGitHubURLWith(rawURL, mirror)
	req, err := http.NewRequestWithContext(withRequestMirror(context.Background(), mirror), "GET", targetURL, nil)
	if err != nil {
		return gitRefProbe{}, false
	}
	req.Header.Set("User-Agent", "mygo-music")
	res, err := noRedirectProbeClient().Do(req)
	if err != nil {
		return gitRefProbe{}, false
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return gitRefProbe{}, false
	}
	var out gitRefProbe
	sc := bufio.NewScanner(io.LimitReader(res.Body, 256*1024))
	for sc.Scan() {
		line := sc.Text()
		// First ref pkt-line may carry NUL-separated capabilities after the ref name.
		if nul := strings.IndexByte(line, 0); nul >= 0 {
			line = line[:nul]
		}
		if out.headSHA == "" && strings.HasSuffix(line, " HEAD") && len(line) >= 45 {
			sha := line[len(line)-45 : len(line)-5]
			if isHexSHA(sha) {
				out.headSHA = sha
			}
		}
		const tagPrefix = " refs/tags/"
		if idx := strings.Index(line, tagPrefix); idx >= 40 {
			sha := line[idx-40 : idx]
			tag := strings.TrimSpace(line[idx+len(tagPrefix):])
			if isHexSHA(sha) && tag != "" && !strings.HasSuffix(tag, "^{}") {
				if _, isSemver := versionNumbers(tag); isSemver {
					if out.latestTag == "" || IsNewer(tag, out.latestTag) {
						out.latestTag = tag
					}
				}
			}
		}
	}
	return out, out.headSHA != "" || out.latestTag != ""
}

// latestViaWebWithMirror resolves a GitHub repository's latest release or
// default-branch archive purely through github.com paths (zero api.github.com),
// enabling file-only China mirrors such as ghfast.top, wget.la, eogh, and glowp.
func latestViaWebWithMirror(repo, mirror string) (*Release, bool) {
	tag, status := probeReleaseTagWithMirror(repo, mirror)
	if status == releaseTagFound {
		dlURL := probeExpandedAssetsWithMirror(repo, tag, mirror)
		if dlURL == "" {
			dlURL = "https://github.com/" + repo + "/archive/refs/tags/" + url.PathEscape(tag) + ".zip"
		}
		return &Release{Repo: repo, Version: tag, url: dlURL, mirror: mirror}, true
	}
	if refs, ok := probeGitRefsWithMirror(repo, mirror); ok {
		// Only infer a semver tag from git refs when a mirror blocked /releases/latest
		// (inconclusive). If GitHub confirmed there is no Release (or in direct mode),
		// stay consistent with upstream Latest() and track the default branch HEAD SHA.
		if mirror != "" && status == releaseProbeInconclusive && refs.latestTag != "" {
			dlURL := probeExpandedAssetsWithMirror(repo, refs.latestTag, mirror)
			if dlURL == "" {
				dlURL = "https://github.com/" + repo + "/archive/refs/tags/" + url.PathEscape(refs.latestTag) + ".zip"
			}
			return &Release{Repo: repo, Version: refs.latestTag, url: dlURL, mirror: mirror}, true
		}
		if refs.headSHA != "" {
			return &Release{
				Repo:    repo,
				Version: refs.headSHA[:min(len(refs.headSHA), 12)],
				url:     "https://github.com/" + repo + "/archive/" + refs.headSHA + ".zip",
				mirror:  mirror,
			}, true
		}
	}
	return nil, false
}
