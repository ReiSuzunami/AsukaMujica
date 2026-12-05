package plugin

import (
	"context"
	"errors"
	"net"
	"net/url"
	"strconv"
	"strings"
)

var (
	// ErrInvalidGitHubMirror reports a rejected GitHub mirror base URL.
	ErrInvalidGitHubMirror = errors.New("invalid GitHub mirror URL")
)

type githubMirrorCtxKey struct{}

func withRequestMirror(ctx context.Context, mirror string) context.Context {
	return context.WithValue(ctx, githubMirrorCtxKey{}, mirror)
}

func requestMirror(ctx context.Context) (string, bool) {
	if ctx == nil {
		return "", false
	}
	v, ok := ctx.Value(githubMirrorCtxKey{}).(string)
	return v, ok
}

// SetGitHubMirror configures an optional HTTPS prefix mirror base URL for
// GitHub marketplace/installer requests (e.g. "https://edgeone.gh-proxy.org").
// Passing "" clears the mirror and restores direct GitHub access.
// Returns the canonical normalized mirror base URL (or "" when cleared).
func SetGitHubMirror(raw string) (string, error) {
	normalized, err := normalizeGitHubMirror(raw)
	if err != nil {
		return "", err
	}
	hooksMu.Lock()
	githubMirrorBase = normalized
	hooksMu.Unlock()
	return normalized, nil
}

// GitHubMirror returns the active normalized GitHub mirror base URL, or "".
func GitHubMirror() string {
	hooksMu.RLock()
	m := githubMirrorBase
	hooksMu.RUnlock()
	return m
}

func normalizeGitHubMirror(raw string) (string, error) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return "", nil
	}
	for _, r := range s {
		if r <= 0x20 || r == 0x7f || r == '\\' {
			return "", errors.New("GitHub mirror URL contains invalid characters")
		}
	}
	if !strings.Contains(s, "://") {
		if strings.HasPrefix(s, "/") {
			return "", ErrInvalidGitHubMirror
		}
		if strings.HasPrefix(strings.ToLower(s), "http:") {
			return "", errors.New("GitHub mirror URL must use HTTPS")
		}
		s = "https://" + s
	}

	u, err := url.Parse(s)
	if err != nil || u.Opaque != "" {
		return "", ErrInvalidGitHubMirror
	}
	if !strings.EqualFold(u.Scheme, "https") {
		return "", errors.New("GitHub mirror URL must use HTTPS")
	}
	if u.User != nil {
		return "", errors.New("GitHub mirror URL must not contain credentials")
	}
	if u.RawQuery != "" || u.Fragment != "" {
		return "", errors.New("GitHub mirror URL must not contain query or fragment")
	}
	rawHost := strings.TrimSuffix(u.Hostname(), ".")
	for _, r := range rawHost {
		if r >= 0x80 {
			return "", ErrInvalidGitHubMirror
		}
	}
	host := strings.ToLower(rawHost)
	if !isSafeMirrorHost(host) {
		return "", ErrInvalidGitHubMirror
	}
	if isGitHubHost(host) {
		return "", errors.New("GitHub mirror URL cannot be a GitHub host; clear to connect directly")
	}
	port := u.Port()
	if port != "" {
		n, err := strconv.Atoi(port)
		if err != nil || n < 1 || n > 65535 {
			return "", errors.New("GitHub mirror URL has an invalid port")
		}
		if n == 443 {
			port = ""
		} else {
			port = strconv.Itoa(n)
		}
	}
	if strings.Contains(u.Path, "://") {
		return "", errors.New("GitHub mirror URL must be a base URL without a target URL")
	}
	for _, seg := range strings.Split(u.Path, "/") {
		if seg == "." || seg == ".." {
			return "", errors.New("GitHub mirror URL has an invalid path")
		}
	}
	cleanPath := strings.TrimRight(u.EscapedPath(), "/")
	if cleanPath != "" {
		for _, seg := range strings.Split(cleanPath, "/") {
			if seg == "." || seg == ".." {
				return "", errors.New("GitHub mirror URL has an invalid path")
			}
		}
		if strings.Contains(strings.ToLower(cleanPath), "%2f") || strings.Contains(strings.ToLower(cleanPath), "%5c") {
			return "", errors.New("GitHub mirror URL has an invalid path")
		}
	}

	authority := host
	if port != "" {
		authority = net.JoinHostPort(host, port)
	} else if strings.Contains(host, ":") {
		authority = "[" + host + "]"
	}
	out := "https://" + authority + cleanPath
	// Round-trip sanity check guarantees the canonical string always parses back identically.
	if _, err := url.Parse(out); err != nil {
		return "", ErrInvalidGitHubMirror
	}
	return out, nil
}

// isSafeMirrorHost accepts ASCII DNS hostnames (punycode for IDN) and unscoped
// IPv4/IPv6 literals, rejecting scoped IPv6 zone IDs (%) and Unicode homographs
// such as U+3002 ("github。com") that could bypass host checks before IDNA.
func isSafeMirrorHost(host string) bool {
	if host == "" || strings.HasPrefix(host, ".") || strings.Contains(host, "..") || strings.Contains(host, "%") {
		return false
	}
	if ip := net.ParseIP(host); ip != nil {
		return true
	}
	if strings.Contains(host, ":") {
		return false
	}
	for i := 0; i < len(host); i++ {
		c := host[i]
		if !((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '-') {
			return false
		}
	}
	return true
}

func isGitHubHost(host string) bool {
	h := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(host), "."))
	switch h {
	case "github.com", "www.github.com", "api.github.com", "codeload.github.com", "uploads.github.com":
		return true
	}
	return strings.HasSuffix(h, ".githubusercontent.com") && len(h) > len(".githubusercontent.com")
}

// rewriteGitHubURLWith prefixes eligible HTTPS GitHub URLs with an active HTTPS
// mirror base URL while preventing double-prefixing and leaving non-GitHub
// URLs untouched.
func rewriteGitHubURLWith(rawURL, mirror string) string {
	if mirror == "" || rawURL == "" {
		return rawURL
	}
	u, err := url.Parse(rawURL)
	if err != nil || u.Host == "" {
		return rawURL
	}
	mirrorURL, mErr := url.Parse(mirror)
	if mErr == nil && sameExactOrigin(u, mirrorURL) {
		return rawURL
	}
	if strings.HasPrefix(rawURL, mirror+"/") {
		return rawURL
	}
	if strings.EqualFold(u.Scheme, "https") && isGitHubHost(u.Hostname()) {
		return mirror + "/" + rawURL
	}
	return rawURL
}

// sanitizeCommunityAvatarWith rewrites HTTPS GitHub avatar URLs through mirror
// when active and drops non-HTTPS URLs, while permitting mirror-hosted HTTPS
// CDN URLs so real-world proxy CDNs continue to work.
func sanitizeCommunityAvatarWith(rawURL, mirror string) string {
	rawURL = strings.TrimSpace(rawURL)
	if rawURL == "" {
		return ""
	}
	if mirror == "" {
		return rawURL
	}
	u, err := url.Parse(rawURL)
	if err != nil || !strings.EqualFold(u.Scheme, "https") || u.Host == "" {
		return ""
	}
	return rewriteGitHubURLWith(rawURL, mirror)
}
