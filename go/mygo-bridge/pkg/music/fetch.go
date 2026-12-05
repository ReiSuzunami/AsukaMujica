package music

import (
	"errors"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"time"
)

// Agent is who the app says it is when fetching what it plays and shows.
const Agent = "MyGoMusic/1.0"

// fetchClient gets covers: they're small, and a slow one shouldn't hold a
// slot for long.
var fetchClient = &http.Client{Timeout: 30 * time.Second}

// maxFetch is the most a cover may take.
const maxFetch = 64 << 20

// ImageHeaders, when set, answers the headers to fetch the picture at u with,
// such as the cookie of a source that keeps its covers behind its session.
// It may answer nil.
var ImageHeaders func(u *url.URL) map[string]string

// SizedImage returns the URL to fetch the picture at u with to show it px
// pixels across: u with its size filled in, where it says it goes with
// {size}, else u itself.
func SizedImage(u string, px int) string {
	if px <= 0 {
		px = placeholderSize
	}
	if !strings.Contains(u, "size") {
		return u
	}
	return sizePlaceholder.ReplaceAllLiteralString(u, strconv.Itoa(px))
}

// placeholderSize is the size a picture whose URL says where its size goes
// is fetched at where nothing asks for one: the most the app shows one at.
const placeholderSize = 600

// sizePlaceholder is where a picture's URL says its size goes, in the URL
// as a source gives it or escaped, as a URL parsed and written again has it.
var sizePlaceholder = regexp.MustCompile(`\{size\}|%7[Bb]size%7[Dd]`)

// Fetch returns what's at url, of the web or a file://, such as a cover.
func Fetch(u string) ([]byte, error) {
	if path, ok := PathOf(u); ok {
		return os.ReadFile(path)
	}
	req, err := http.NewRequest("GET", u, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("User-Agent", Agent)
	var headers map[string]string
	if ImageHeaders != nil {
		headers = ImageHeaders(req.URL)
	}
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	res, err := HeadersStay(fetchClient, req.URL.Hostname(), headers).Do(req)
	if err != nil {
		return nil, err
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return nil, errors.New(res.Status)
	}
	return io.ReadAll(io.LimitReader(res.Body, maxFetch))
}

func isDefaultPort(u *url.URL) bool {
	p := u.Port()
	if p == "" {
		return true
	}
	return (strings.EqualFold(u.Scheme, "https") && p == "443") ||
		(strings.EqualFold(u.Scheme, "http") && p == "80")
}

func effectivePort(u *url.URL) string {
	if p := u.Port(); p != "" {
		return p
	}
	switch strings.ToLower(u.Scheme) {
	case "https":
		return "443"
	case "http":
		return "80"
	default:
		return ""
	}
}

func sameHostOrSubdomain(origin, target *url.URL) bool {
	if origin == nil || target == nil {
		return false
	}
	if effectivePort(origin) != effectivePort(target) && !(isDefaultPort(origin) && isDefaultPort(target)) {
		return false
	}
	oh := strings.ToLower(origin.Hostname())
	th := strings.ToLower(target.Hostname())
	if oh == "" || th == "" {
		return false
	}
	if th == oh {
		return true
	}
	if net.ParseIP(oh) != nil || net.ParseIP(th) != nil {
		return false
	}
	return strings.HasSuffix(th, "."+oh)
}

func isHTTPSDowngrade(from, to *url.URL) bool {
	return from != nil && to != nil &&
		strings.EqualFold(from.Scheme, "https") && !strings.EqualFold(to.Scheme, "https")
}

func isCredentialHeader(name string) bool {
	n := strings.ToLower(name)
	switch n {
	case "cookie", "authorization", "proxy-authorization":
		return true
	}
	for _, kw := range []string{"auth", "token", "key", "secret", "session"} {
		if strings.Contains(n, kw) {
			return true
		}
	}
	return false
}

// RedirectStripCredentials implements the unified redirect header policy:
//   - Same host or subdomain (including http->https upgrades): keep headers.
//   - Cross-site redirects: strip credential headers while keeping Referer,
//     Origin, User-Agent, Range, and Content-Type.
//   - https->http downgrades (even same host): strip credentials and Referer.
// Once stripped on any hop, headers stay stripped across subsequent hops.
func RedirectStripCredentials(next *http.Request, via []*http.Request) error {
	return checkRedirectHeaders(next, via, "")
}

func checkRedirectHeaders(next *http.Request, via []*http.Request, explicitHost string) error {
	if len(via) >= 10 {
		return errors.New("stopped after 10 redirects")
	}
	if len(via) == 0 {
		return nil
	}
	origin := via[0].URL
	downgraded := isHTTPSDowngrade(origin, next.URL) || isHTTPSDowngrade(via[len(via)-1].URL, next.URL)
	crossSite := !sameHostOrSubdomain(origin, next.URL)
	if explicitHost != "" {
		th := strings.ToLower(next.URL.Hostname())
		if th != explicitHost && (net.ParseIP(explicitHost) != nil || !strings.HasSuffix(th, "."+explicitHost)) {
			crossSite = true
		}
	}
	for i := 1; i < len(via); i++ {
		if isHTTPSDowngrade(origin, via[i].URL) || isHTTPSDowngrade(via[i-1].URL, via[i].URL) {
			downgraded = true
		}
		if !sameHostOrSubdomain(origin, via[i].URL) {
			crossSite = true
		}
	}
	if downgraded {
		for k := range next.Header {
			if isCredentialHeader(k) || strings.EqualFold(k, "referer") {
				next.Header.Del(k)
			}
		}
	} else if crossSite {
		for k := range next.Header {
			if isCredentialHeader(k) {
				next.Header.Del(k)
			}
		}
	}
	return nil
}

// HeadersStay returns client, or, with headers to send, one like it that
// enforces the unified redirect header policy across redirect chains.
func HeadersStay(client *http.Client, host string, headers map[string]string) *http.Client {
	if len(headers) == 0 {
		return client
	}
	host = strings.ToLower(host)
	c := *client
	c.CheckRedirect = func(next *http.Request, via []*http.Request) error {
		return checkRedirectHeaders(next, via, host)
	}
	return &c
}

// FileURL is the file:// URL of a path.
func FileURL(path string) string {
	path = filepath.ToSlash(path)
	if !strings.HasPrefix(path, "/") {
		path = "/" + path // C:/Music
	}
	return (&url.URL{Scheme: "file", Path: path}).String()
}

// PathOf returns the path a file:// URL names, and whether u is one.
func PathOf(u string) (string, bool) {
	if !strings.HasPrefix(u, "file:") {
		return "", false
	}
	parsed, err := url.Parse(u)
	if err != nil || parsed.Path == "" {
		return "", false
	}
	path := parsed.Path
	if runtime.GOOS == "windows" {
		path = strings.TrimPrefix(path, "/")
	}
	return filepath.FromSlash(path), true
}
