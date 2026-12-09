package lt

import (
	"context"
	"crypto/tls"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// defaultCFEdgeIPs spans verified Cloudflare AS13335 Anycast prefixes that accept
// traffic for DefaultSignalURL (no 1034 Edge IP Restricted) so that when default
// DNS lands on a congested route on mainland China ISPs, the fastest reachable
// edge wins via parallel TLS racing with full certificate verification.
var defaultCFEdgeIPs = []string{
	"104.17.2.81",
	"104.18.2.161",
	"162.159.135.42",
	"188.114.96.3",
}

const (
	cfEdgeCacheTTL       = 10 * time.Minute
	cfCachedDialTimeout  = 3 * time.Second
	cfFakeIPProbeTimeout = 100 * time.Millisecond
)

type cfEdgeDialer struct {
	targetHost string
	edgeIPs    []string
	dialFn     func(ctx context.Context, network, addr string) (net.Conn, error)
	tlsWrapFn  func(ctx context.Context, raw net.Conn, serverName string) (net.Conn, error)
	lookupFn   func(ctx context.Context, host string) ([]net.IPAddr, error)
	cacheTTL   time.Duration

	mu         sync.Mutex
	cachedAddr string
	cachedAt   time.Time
}

func defaultTLSWrap(ctx context.Context, raw net.Conn, serverName string) (net.Conn, error) {
	tlsConn := tls.Client(raw, &tls.Config{
		ServerName: serverName,
		NextProtos: []string{"h2", "http/1.1"},
		MinVersion: tls.VersionTLS12,
	})
	if err := tlsConn.HandshakeContext(ctx); err != nil {
		_ = raw.Close()
		return nil, err
	}
	return tlsConn, nil
}

func newCFEdgeDialer(
	targetHost string,
	edgeIPs []string,
	dialFn func(context.Context, string, string) (net.Conn, error),
) *cfEdgeDialer {
	if dialFn == nil {
		base := &net.Dialer{Timeout: 8 * time.Second, KeepAlive: 30 * time.Second}
		dialFn = base.DialContext
	}
	return &cfEdgeDialer{
		targetHost: strings.ToLower(strings.TrimSpace(targetHost)),
		edgeIPs:    edgeIPs,
		dialFn:     dialFn,
		tlsWrapFn:  defaultTLSWrap,
		lookupFn:   net.DefaultResolver.LookupIPAddr,
		cacheTTL:   cfEdgeCacheTTL,
	}
}

func isFakeIP(ip net.IP) bool {
	ip4 := ip.To4()
	if ip4 == nil {
		return false
	}
	// RFC 2544 benchmarking range 198.18.0.0/15, widely used by TUN/fake-ip proxies.
	return ip4[0] == 198 && (ip4[1]&0xfe) == 18
}

func (d *cfEdgeDialer) isProxiedFakeIP(ctx context.Context, host string) bool {
	if d.lookupFn == nil {
		return false
	}
	lctx, cancel := context.WithTimeout(ctx, cfFakeIPProbeTimeout)
	defer cancel()
	addrs, err := d.lookupFn(lctx, host)
	if err != nil {
		return false
	}
	for _, a := range addrs {
		if isFakeIP(a.IP) {
			return true
		}
	}
	return false
}

func (d *cfEdgeDialer) dialTLSOne(ctx context.Context, network, target, serverName string) (net.Conn, error) {
	raw, err := d.dialFn(ctx, network, target)
	if err != nil {
		return nil, err
	}
	if d.tlsWrapFn == nil {
		return raw, nil
	}
	return d.tlsWrapFn(ctx, raw, serverName)
}

// DialTLSContext races TCP+TLS handshakes across default DNS and Cloudflare
// Anycast edge IPs for targetHost:443, caching the winning endpoint. Non-target
// hosts and fake-ip TUN environments bypass racing and dial directly.
func (d *cfEdgeDialer) DialTLSContext(ctx context.Context, network, addr string) (net.Conn, error) {
	// net/http wraps dial contexts with WithoutCancel and ignores TLSHandshakeTimeout when
	// DialTLSContext is set; bound the whole TCP+TLS attempt so blackholed handshakes can't leak.
	ctx, dialCancel := context.WithTimeout(ctx, 10*time.Second)
	defer dialCancel()

	host, port, err := net.SplitHostPort(addr)
	if err != nil || d.targetHost == "" || !strings.EqualFold(host, d.targetHost) || port != "443" || len(d.edgeIPs) == 0 {
		return d.dialTLSOne(ctx, network, addr, host)
	}
	if d.isProxiedFakeIP(ctx, host) {
		return d.dialTLSOne(ctx, network, addr, host)
	}

	if cached := d.getCached(); cached != "" {
		cctx, cancel := context.WithTimeout(ctx, cfCachedDialTimeout)
		conn, cerr := d.dialTLSOne(cctx, network, cached, host)
		cancel()
		if cerr == nil {
			return conn, nil
		}
		if ctx.Err() != nil {
			return nil, cerr
		}
		d.clearCached(cached)
	}

	targets := make([]string, 0, 1+len(d.edgeIPs))
	targets = append(targets, addr)
	for _, ip := range d.edgeIPs {
		targets = append(targets, net.JoinHostPort(ip, port))
	}

	type dialRes struct {
		conn net.Conn
		addr string
	}
	raceCtx, cancel := context.WithCancel(ctx)
	defer cancel()

	var claimed atomic.Bool
	winCh := make(chan dialRes, 1)

	var (
		errMu   sync.Mutex
		lastErr error
		wg      sync.WaitGroup
	)

	for _, target := range targets {
		wg.Add(1)
		go func(t string) {
			defer wg.Done()
			conn, derr := d.dialTLSOne(raceCtx, network, t, host)
			if derr != nil {
				errMu.Lock()
				if lastErr == nil {
					lastErr = derr
				}
				errMu.Unlock()
				return
			}
			if !claimed.Swap(true) {
				winCh <- dialRes{conn: conn, addr: t}
				cancel()
				return
			}
			_ = conn.Close()
		}(target)
	}

	allDone := make(chan struct{})
	go func() {
		wg.Wait()
		close(allDone)
	}()

	select {
	case win := <-winCh:
		d.setCached(win.addr)
		return win.conn, nil
	case <-allDone:
		select {
		case win := <-winCh:
			d.setCached(win.addr)
			return win.conn, nil
		default:
		}
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		errMu.Lock()
		err := lastErr
		errMu.Unlock()
		return nil, err
	case <-ctx.Done():
		// Drain any winner that arrived concurrently with cancellation so no FD leaks.
		go func() {
			<-allDone
			select {
			case win := <-winCh:
				_ = win.conn.Close()
			default:
			}
		}()
		return nil, ctx.Err()
	}
}

func (d *cfEdgeDialer) getCached() string {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.cachedAddr == "" || time.Since(d.cachedAt) >= d.cacheTTL {
		return ""
	}
	return d.cachedAddr
}

func (d *cfEdgeDialer) setCached(addr string) {
	d.mu.Lock()
	d.cachedAddr = addr
	d.cachedAt = time.Now()
	d.mu.Unlock()
}

func (d *cfEdgeDialer) clearCached(addr string) {
	d.mu.Lock()
	if d.cachedAddr == addr {
		d.cachedAddr = ""
		d.cachedAt = time.Time{}
	}
	d.mu.Unlock()
}

func (d *cfEdgeDialer) clearAllCached() {
	d.mu.Lock()
	d.cachedAddr = ""
	d.cachedAt = time.Time{}
	d.mu.Unlock()
}

// cfEdgeRoundTripper invalidates the cached edge IP when an HTTP-level failure
// (e.g. Cloudflare 403 / 1034 Edge IP Restricted or 5xx) or transport error occurs.
type cfEdgeRoundTripper struct {
	base   http.RoundTripper
	dialer *cfEdgeDialer
}

func (rt *cfEdgeRoundTripper) RoundTrip(req *http.Request) (*http.Response, error) {
	resp, err := rt.base.RoundTrip(req)
	if req.URL != nil && strings.EqualFold(req.URL.Hostname(), rt.dialer.targetHost) {
		if err != nil || (resp != nil && (resp.StatusCode == http.StatusForbidden || resp.StatusCode >= 500)) {
			rt.dialer.clearAllCached()
		}
	}
	return resp, err
}

var (
	signalTransportOnce sync.Once
	signalRoundTripper  http.RoundTripper
)

func defaultSignalHost() string {
	u, err := url.Parse(DefaultSignalURL)
	if err != nil {
		return ""
	}
	return u.Hostname()
}

// newSignalHTTPClient returns an http.Client sharing a keep-alive HTTP/2
// transport that races Cloudflare Anycast edge IPs (through TLS handshake) for
// DefaultSignalURL while leaving custom/self-hosted servers and proxies untouched.
func newSignalHTTPClient(timeout time.Duration) *http.Client {
	signalTransportOnce.Do(func() {
		dialer := newCFEdgeDialer(defaultSignalHost(), defaultCFEdgeIPs, nil)
		tr := &http.Transport{
			Proxy:                 http.ProxyFromEnvironment,
			DialTLSContext:        dialer.DialTLSContext,
			ForceAttemptHTTP2:     true,
			MaxIdleConns:          16,
			IdleConnTimeout:       90 * time.Second,
			TLSHandshakeTimeout:   8 * time.Second,
			ExpectContinueTimeout: 1 * time.Second,
			HTTP2: &http.HTTP2Config{
				SendPingTimeout: 15 * time.Second,
				PingTimeout:     5 * time.Second,
			},
		}
		signalRoundTripper = &cfEdgeRoundTripper{base: tr, dialer: dialer}
	})
	return &http.Client{
		Transport: signalRoundTripper,
		Timeout:   timeout,
	}
}
