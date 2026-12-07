package plugin

import (
	"crypto/tls"
	"crypto/x509"
	_ "embed"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/AsukaMujica/mygo-bridge/pkg/music"
	"github.com/MoeForge/moejs"
)

//go:embed certs/asuka_isrg_root_x1.pem
var isrgRootX1PEM []byte

//go:embed certs/asuka_isrg_root_x2.pem
var isrgRootX2PEM []byte

const maxConcurrentSpawns = 8

// SpawnProcess abstracts a plugin-spawned process so Android can provide a
// virtual/native process handler while keeping identical JS semantics and
// lifecycle tracking.
type SpawnProcess interface {
	PID() int
	Write(text string) error
	CloseStdin() error
	ReadLine() (string, bool)
	Wait() int
	Kill() error
	ErrorOutput() string
}

// ReleasableSpawnProcess is an optional interface implemented by host spawn
// handles that hold native/Kotlin resources requiring explicit release once
// stdout hits EOF and Wait completes (or when the plugin VM shuts down).
type ReleasableSpawnProcess interface {
	Release()
}

// SpawnHandler starts a process on behalf of a plugin after permission & grant checks pass.
type SpawnHandler func(pluginID, dir, command string, args []string) (SpawnProcess, error)

var (
	memoryLimitBytes atomic.Int64
	proxyURLAtomic   atomic.Pointer[url.URL]

	hooksMu          sync.RWMutex
	spawnHandler     SpawnHandler
	overrideGHToken  string
	githubMirrorBase string

	sharedTransport *http.Transport
)

func init() {
	memoryLimitBytes.Store(memoryLimit)

	rootCAs, err := x509.SystemCertPool()
	if err != nil || rootCAs == nil {
		rootCAs = x509.NewCertPool()
	}
	rootCAs.AppendCertsFromPEM(isrgRootX1PEM)
	rootCAs.AppendCertsFromPEM(isrgRootX2PEM)

	tr := http.DefaultTransport.(*http.Transport).Clone()
	tr.TLSClientConfig = &tls.Config{
		RootCAs:    rootCAs,
		MinVersion: tls.VersionTLS12,
	}
	tr.Proxy = dynamicProxy
	sharedTransport = tr

	// Replace installClient once during init (no runtime struct mutation race).
	installClient = &http.Client{
		Timeout:       10 * time.Minute,
		Transport:     sharedTransport,
		CheckRedirect: checkGitHubInstallRedirect,
	}
}

func dynamicProxy(req *http.Request) (*url.URL, error) {
	if u := proxyURLAtomic.Load(); u != nil {
		return u, nil
	}
	return http.ProxyFromEnvironment(req)
}

// SetMemoryLimit sets the per-plugin JS runtime memory limit in bytes.
// Pass <= 0 to restore the upstream default (256 MiB).
func SetMemoryLimit(limit int64) {
	if limit <= 0 {
		limit = memoryLimit
	}
	memoryLimitBytes.Store(limit)
}

func getMemoryLimit() int64 {
	if n := memoryLimitBytes.Load(); n > 0 {
		return n
	}
	return memoryLimit
}

// SetSpawnHandler installs (or clears when nil) a host spawn handler.
func SetSpawnHandler(h SpawnHandler) {
	hooksMu.Lock()
	spawnHandler = h
	hooksMu.Unlock()
}

func getSpawnHandler() SpawnHandler {
	hooksMu.RLock()
	h := spawnHandler
	hooksMu.RUnlock()
	return h
}

// SetGitHubToken injects a runtime GitHub PAT (e.g. from Android Keystore).
// Passing "" clears the override and resets tokenRefused.
func SetGitHubToken(token string) {
	hooksMu.Lock()
	overrideGHToken = strings.TrimSpace(token)
	hooksMu.Unlock()
	tokenRefused.Store(false)
}

func runtimeGitHubToken() string {
	hooksMu.RLock()
	t := overrideGHToken
	hooksMu.RUnlock()
	return t
}

// SetHTTPProxy configures an optional HTTP/HTTPS/SOCKS5 proxy URL dynamically
// for both running plugins and GitHub marketplace/installer HTTP clients.
// Passing "" restores http.ProxyFromEnvironment.
func SetHTTPProxy(raw string) error {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		proxyURLAtomic.Store(nil)
		return nil
	}
	u, err := url.Parse(raw)
	if err != nil || u.Host == "" {
		return fmt.Errorf("invalid proxy URL: %q", raw)
	}
	switch strings.ToLower(u.Scheme) {
	case "http", "https", "socks5", "socks5h":
	default:
		return fmt.Errorf("unsupported proxy scheme: %q", u.Scheme)
	}
	proxyURLAtomic.Store(u)
	return nil
}

// FlushIdleConnections closes idle pooled HTTP/TLS sockets on sharedTransport
// after Android network transitions or Doze wakeups so subsequent plugin calls
// never stall on stale half-open connections.
func FlushIdleConnections() {
	if sharedTransport != nil {
		sharedTransport.CloseIdleConnections()
	}
}

func newPluginHTTPClient() *http.Client {
	return &http.Client{
		Timeout:       10 * time.Minute,
		Transport:     sharedTransport,
		CheckRedirect: music.RedirectStripCredentials,
	}
}

// ValidPluginID reports whether id is a safe single-segment plugin directory name.
func ValidPluginID(id string) bool {
	return id != "" && id != reservedLocalID && pluginName.MatchString(id)
}

// SweepStaleStaging removes leftover .installing-* directories left behind by
// interrupted or crashed installs.
func SweepStaleStaging(dir string) {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return
	}
	for _, e := range entries {
		if e.IsDir() && strings.HasPrefix(e.Name(), ".installing-") {
			_ = os.RemoveAll(filepath.Join(dir, e.Name()))
		}
	}
}

// DirFingerprint returns a lightweight change-detection signature of a plugin's
// directory on disk (manifest + origin + main file metadata) so Discover can
// skip reloading unchanged plugins without interrupting running VMs.
func DirFingerprint(dir string) string {
	var b strings.Builder
	statInto := func(name string) {
		info, err := os.Stat(filepath.Join(dir, name))
		if err != nil {
			b.WriteString(name + ":missing;")
			return
		}
		b.WriteString(name)
		b.WriteByte(':')
		b.WriteString(strconv.FormatInt(info.ModTime().UnixNano(), 10))
		b.WriteByte(':')
		b.WriteString(strconv.FormatInt(info.Size(), 10))
		b.WriteByte(';')
	}
	statInto("plugin.json")
	statInto(originFile)
	// Also inspect main file if present.
	if raw, err := os.ReadFile(filepath.Join(dir, "plugin.json")); err == nil {
		// Quick scan for main entry; defaults to index.js.
		mainName := "index.js"
		if idx := strings.Index(string(raw), `"main"`); idx >= 0 {
			rest := string(raw)[idx+6:]
			if q1 := strings.IndexByte(rest, '"'); q1 >= 0 {
				rest = rest[q1+1:]
				if q2 := strings.IndexByte(rest, '"'); q2 >= 0 && filepath.IsLocal(rest[:q2]) {
					mainName = rest[:q2]
				}
			}
		}
		statInto(mainName)
	}
	return b.String()
}

// Exports returns the sorted list of statically discovered ESM export names.
func (p *Plugin) Exports() []string {
	out := make([]string, 0, len(p.exports))
	for name := range p.exports {
		out = append(out, name)
	}
	slices.Sort(out)
	return out
}

// Manifest returns a copy of the plugin's parsed manifest.
func (p *Plugin) Manifest() Manifest {
	return p.manifest
}

// AsksForMore reports whether wants requests any network host or process entry
// that had did not already include (matching upstream asksForMore semantics).
func AsksForMore(had, wants Permissions) bool {
	return ProcessAsksForMore(had, wants) || permSliceMore(had.Network, wants.Network)
}

// ProcessAsksForMore reports whether wants adds any process permission beyond had.
func ProcessAsksForMore(had, wants Permissions) bool {
	return permSliceMore(had.Process, wants.Process)
}

func permSliceMore(had, wants []string) bool {
	if slices.Contains(had, "*") {
		return false
	}
	for _, w := range wants {
		if !slices.Contains(had, w) {
			return true
		}
	}
	return false
}

// CheckLatestVersionNoQuota checks for a repository's latest version string
// (release tag or 12-char default branch HEAD SHA) without consuming GitHub
// REST API quota. It NEVER constructs a download URL so actual installation
// always goes through Fetch/Latest + pickAsset.
func CheckLatestVersionNoQuota(repo string) (string, error) {
	mirror := GitHubMirror()
	if githubAPI != "https://api.github.com" || (mirror == "" && withToken()) {
		rel, err := Latest(repo)
		if err != nil {
			return "", err
		}
		return rel.Version, nil
	}

	// 1. Check latest release via github.com/<repo>/releases/latest (direct or mirrored).
	tag, status := probeReleaseTagWithMirror(repo, mirror)
	if status == releaseTagFound {
		return tag, nil
	}

	// 2. No release (or releases/latest blocked by file-only mirror): probe git smart HTTP info/refs.
	// Only infer a semver tag from git refs when a mirror blocked /releases/latest
	// (inconclusive). When no release is confirmed (or in direct mode), return
	// HEAD SHA[:12] to match Latest() and avoid false update loops on tag-only repos.
	if refs, ok := probeGitRefsWithMirror(repo, mirror); ok {
		if mirror != "" && status == releaseProbeInconclusive && refs.latestTag != "" {
			return refs.latestTag, nil
		}
		if refs.headSHA != "" {
			return refs.headSHA[:min(len(refs.headSHA), 12)], nil
		}
	}

	// 3. Fallback to standard GitHub REST API.
	rel, err := Latest(repo)
	if err != nil {
		return "", err
	}
	return rel.Version, nil
}

func isHexSHA(s string) bool {
	if len(s) != 40 {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		if !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')) {
			return false
		}
	}
	return true
}

func (p *Plugin) spawnWithHandler(v *vm, h SpawnHandler, command string, cmdArgs []string) (moejs.Value, error) {
	v.mu.Lock()
	if v.closed {
		v.mu.Unlock()
		return moejs.Undefined(), errors.New("plugin VM is closed")
	}
	if len(v.customProcs) >= maxConcurrentSpawns {
		v.mu.Unlock()
		return moejs.Undefined(), fmt.Errorf("too many concurrent spawned processes (limit %d)", maxConcurrentSpawns)
	}
	v.mu.Unlock()

	proc, err := h(p.manifest.ID, p.dir, command, cmdArgs)
	if err != nil {
		return moejs.Undefined(), err
	}

	v.mu.Lock()
	closed := v.closed
	if !closed {
		v.customProcs[proc] = true
	}
	v.mu.Unlock()
	if closed {
		_ = proc.Kill()
		if r, ok := proc.(ReleasableSpawnProcess); ok {
			r.Release()
		}
		return moejs.Undefined(), errors.New("plugin VM is closed")
	}

	// Single reader goroutine + buffered channel prevents plugins from spawning
	// unbounded OS threads via concurrent readLine() calls.
	lines := make(chan string, 256)
	done := make(chan int, 1)

	var releaseOnce sync.Once
	release := func() {
		releaseOnce.Do(func() {
			if r, ok := proc.(ReleasableSpawnProcess); ok {
				r.Release()
			}
		})
	}

	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		for {
			line, ok := proc.ReadLine()
			if !ok {
				close(lines)
				return
			}
			lines <- line
		}
	}()
	go func() {
		defer wg.Done()
		code := proc.Wait()
		v.mu.Lock()
		delete(v.customProcs, proc)
		v.mu.Unlock()
		done <- code
		close(done)
	}()

	var (
		waitMu   sync.Mutex
		exitCode int
		waited   bool
	)
	waitOnce := func() int {
		waitMu.Lock()
		defer waitMu.Unlock()
		if !waited {
			exitCode = <-done
			waited = true
		}
		return exitCode
	}

	// Release host resources only after both stdout EOF and process exit finish,
	// leaving stderr snapshot readable inside proc until JS finishes reading it.
	go func() {
		wg.Wait()
		// Keep stderr accessible briefly? No: hostSpawnProcess caches final
		// errorOutput before Release(), so Release() is safe immediately here.
		release()
	}()

	return v.rt.FromGo(map[string]any{
		"pid": proc.PID(),
		"errorOutput": moejs.NativeFunc(func(*moejs.Realm, moejs.Value, []moejs.Value) (moejs.Value, error) {
			return moejs.String(proc.ErrorOutput()), nil
		}),
		"write": moejs.NativeFunc(func(_ *moejs.Realm, _ moejs.Value, a []moejs.Value) (moejs.Value, error) {
			return moejs.Undefined(), proc.Write(moejs.Arg(a, 0).String())
		}),
		"closeStdin": moejs.NativeFunc(func(*moejs.Realm, moejs.Value, []moejs.Value) (moejs.Value, error) {
			return moejs.Undefined(), proc.CloseStdin()
		}),
		"kill": moejs.NativeFunc(func(*moejs.Realm, moejs.Value, []moejs.Value) (moejs.Value, error) {
			return moejs.Undefined(), proc.Kill()
		}),
		"readLine": moejs.NativeFunc(func(*moejs.Realm, moejs.Value, []moejs.Value) (moejs.Value, error) {
			promise, settle := v.loop.NewPromise()
			go func() {
				line, ok := <-lines
				settle(func(rt *moejs.Runtime) (moejs.Value, error) {
					if !ok {
						return moejs.Null(), nil
					}
					return moejs.String(line), nil
				})
			}()
			return promise, nil
		}),
		"wait": moejs.NativeFunc(func(*moejs.Realm, moejs.Value, []moejs.Value) (moejs.Value, error) {
			promise, settle := v.loop.NewPromise()
			go func() {
				code := waitOnce()
				settle(func(rt *moejs.Runtime) (moejs.Value, error) {
					return rt.FromGo(code)
				})
			}()
			return promise, nil
		}),
	})
}
