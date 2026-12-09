package lt

import (
	"context"
	"errors"
	"net"
	"net/http"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestCFEdgeDialerBypassesNonTargetHosts(t *testing.T) {
	var called string
	d := newCFEdgeDialer("jam.asuka-mujica.rei.ci", []string{"104.17.2.81"}, func(_ context.Context, _, addr string) (net.Conn, error) {
		called = addr
		c1, c2 := net.Pipe()
		_ = c2.Close()
		return c1, nil
	})
	d.tlsWrapFn = nil
	d.lookupFn = nil

	conn, err := d.DialTLSContext(context.Background(), "tcp", "127.0.0.1:8080")
	if err != nil {
		t.Fatal(err)
	}
	_ = conn.Close()
	if called != "127.0.0.1:8080" {
		t.Fatalf("expected direct dial to 127.0.0.1:8080, got %q", called)
	}
}

func TestCFEdgeDialerSkipsRacingOnFakeIPProxy(t *testing.T) {
	var called []string
	d := newCFEdgeDialer("jam.asuka-mujica.rei.ci", []string{"104.17.2.81", "162.159.135.42"}, func(_ context.Context, _, addr string) (net.Conn, error) {
		called = append(called, addr)
		c1, c2 := net.Pipe()
		_ = c2.Close()
		return c1, nil
	})
	d.tlsWrapFn = nil
	d.lookupFn = func(_ context.Context, _ string) ([]net.IPAddr, error) {
		return []net.IPAddr{{IP: net.IPv4(198, 18, 0, 42)}}, nil
	}

	conn, err := d.DialTLSContext(context.Background(), "tcp", "jam.asuka-mujica.rei.ci:443")
	if err != nil {
		t.Fatal(err)
	}
	_ = conn.Close()
	if len(called) != 1 || called[0] != "jam.asuka-mujica.rei.ci:443" {
		t.Fatalf("expected fake-ip to bypass racing and dial hostname directly, got %v", called)
	}
}

func TestCFEdgeDialerPicksFastestCachesAndRecoversOnFailure(t *testing.T) {
	var (
		mu         sync.Mutex
		phase      atomic.Int32
		phase2Addrs []string
		failFast   atomic.Bool
	)

	d := newCFEdgeDialer("jam.asuka-mujica.rei.ci", []string{"104.17.2.81", "162.159.135.42"}, func(ctx context.Context, _, addr string) (net.Conn, error) {
		// Ignore already-canceled goroutines from an earlier race that were scheduled late.
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		if phase.Load() == 2 {
			mu.Lock()
			phase2Addrs = append(phase2Addrs, addr)
			mu.Unlock()
		}

		switch addr {
		case "104.17.2.81:443":
			if failFast.Load() {
				return nil, errors.New("edge down")
			}
			c1, c2 := net.Pipe()
			_ = c2.Close()
			return c1, nil
		case "162.159.135.42:443":
			select {
			case <-time.After(35 * time.Millisecond):
				c1, c2 := net.Pipe()
				_ = c2.Close()
				return c1, nil
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		default:
			select {
			case <-time.After(80 * time.Millisecond):
				c1, c2 := net.Pipe()
				_ = c2.Close()
				return c1, nil
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		}
	})
	d.tlsWrapFn = nil
	d.lookupFn = nil

	// 1st dial: races all 3 targets, 104.17.2.81:443 wins and gets cached.
	phase.Store(1)
	c, err := d.DialTLSContext(context.Background(), "tcp", "jam.asuka-mujica.rei.ci:443")
	if err != nil {
		t.Fatal(err)
	}
	_ = c.Close()
	if got := d.getCached(); got != "104.17.2.81:443" {
		t.Fatalf("expected cached winner 104.17.2.81:443, got %q", got)
	}

	// 2nd dial: reuses cached winner without fanning out to other candidates.
	phase.Store(2)
	c, err = d.DialTLSContext(context.Background(), "tcp", "jam.asuka-mujica.rei.ci:443")
	if err != nil {
		t.Fatal(err)
	}
	_ = c.Close()
	mu.Lock()
	gotPhase2 := append([]string(nil), phase2Addrs...)
	mu.Unlock()
	if len(gotPhase2) != 1 || gotPhase2[0] != "104.17.2.81:443" {
		t.Fatalf("expected cached dial only to 104.17.2.81:443, got %v", gotPhase2)
	}

	// 3rd dial: cached winner fails -> cache invalidated -> re-races and 162.159.135.42:443 wins.
	phase.Store(3)
	failFast.Store(true)
	c, err = d.DialTLSContext(context.Background(), "tcp", "jam.asuka-mujica.rei.ci:443")
	if err != nil {
		t.Fatal(err)
	}
	_ = c.Close()
	if got := d.getCached(); got != "162.159.135.42:443" {
		t.Fatalf("expected failover winner 162.159.135.42:443, got %q", got)
	}
}

type fakeRoundTripper func(*http.Request) (*http.Response, error)

func (f fakeRoundTripper) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestCFEdgeRoundTripperEvictsCacheOn403(t *testing.T) {
	d := newCFEdgeDialer("jam.asuka-mujica.rei.ci", []string{"104.17.2.81"}, nil)
	d.setCached("104.17.2.81:443")

	rt := &cfEdgeRoundTripper{
		dialer: d,
		base: fakeRoundTripper(func(*http.Request) (*http.Response, error) {
			return &http.Response{StatusCode: http.StatusForbidden}, nil
		}),
	}
	req, _ := http.NewRequest(http.MethodGet, "https://jam.asuka-mujica.rei.ci/healthz", nil)
	_, err := rt.RoundTrip(req)
	if err != nil {
		t.Fatal(err)
	}
	if got := d.getCached(); got != "" {
		t.Fatalf("expected 403 to evict cached edge IP, still cached %q", got)
	}
}
