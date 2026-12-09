package lt

import (
	"context"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/pion/logging"
	"github.com/pion/stun/v4"
	"github.com/pion/turn/v5"
)

// fakeSTUN answers Binding Requests with a fixed mapped port (silent: never answers).
func fakeSTUN(t *testing.T, mappedPort int, silent bool) string {
	t.Helper()
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = pc.Close() })
	go func() {
		buf := make([]byte, 1500)
		for {
			n, from, err := pc.ReadFrom(buf)
			if err != nil {
				return
			}
			if silent {
				continue
			}
			req := &stun.Message{Raw: append([]byte(nil), buf[:n]...)}
			if req.Decode() != nil {
				continue
			}
			res, err := stun.Build(stun.NewTransactionIDSetter(req.TransactionID), stun.BindingSuccess,
				&stun.XORMappedAddress{IP: net.IPv4(203, 0, 113, 7), Port: mappedPort})
			if err == nil {
				_, _ = pc.WriteTo(res.Raw, from)
			}
		}
	}()
	return pc.LocalAddr().String()
}

// fakeTURN is a real pion TURN server on loopback UDP with one static user.
func fakeTURN(t *testing.T, user, pass string) string {
	t.Helper()
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	lf := logging.NewDefaultLoggerFactory()
	lf.DefaultLogLevel = logging.LogLevelError
	key := turn.GenerateAuthKey(user, "lt.test", pass)
	srv, err := turn.NewServer(turn.ServerConfig{
		Realm:         "lt.test",
		LoggerFactory: lf,
		AuthHandler: func(ra *turn.RequestAttributes) (string, []byte, bool) {
			if ra.Username == user {
				return ra.Username, key, true
			}
			return "", nil, false
		},
		PacketConnConfigs: []turn.PacketConnConfig{{
			PacketConn: pc,
			RelayAddressGenerator: &turn.RelayAddressGeneratorStatic{
				RelayAddress: net.ParseIP("127.0.0.1"), Address: "127.0.0.1",
			},
		}},
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = srv.Close() })
	return pc.LocalAddr().String()
}

func fakeSignal(t *testing.T, status int, creds turnCredsResp) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/turn-creds" || r.Method != http.MethodPost || len(r.URL.Query().Get("slot")) != 43 {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		w.WriteHeader(status)
		_ = json.NewEncoder(w).Encode(creds)
	}))
	t.Cleanup(srv.Close)
	return srv
}

func testDeps(fallback ...string) diagDeps {
	return diagDeps{client: &http.Client{Timeout: 2 * time.Second}, fallbackSTUN: fallback, stunTimeout: 400 * time.Millisecond, turnTimeout: 3 * time.Second}
}

// assertNoLeak: the report carries no address, URL scheme, user or password.
func assertNoLeak(t *testing.T, rep DiagReport, secrets ...string) {
	t.Helper()
	raw, _ := json.Marshal(rep)
	for _, s := range append([]string{"127.0.0.1", "203.0.113", "turn:", "stun:"}, secrets...) {
		if strings.Contains(string(raw), s) {
			t.Fatalf("diagnostic report leaks %q: %s", s, raw)
		}
	}
}

func TestDiagnoseReachableConeWithWorkingTURN(t *testing.T) {
	a, b := fakeSTUN(t, 40001, false), fakeSTUN(t, 40001, false)
	turnAddr := fakeTURN(t, "diag-user", "diag-pass")
	srv := fakeSignal(t, 200, turnCredsResp{
		URLs:     []string{"stun:" + a, "stun:" + b, "turn:" + turnAddr + "?transport=udp"},
		Username: "diag-user", Password: "diag-pass",
	})
	rep := diagnoseWith(context.Background(), srv.URL, testDeps())
	if rep.Server.State != "ok" || rep.UDP.Code != "cone" || rep.Turn.State != "ok" {
		t.Fatalf("unexpected report: %+v", rep)
	}
	assertNoLeak(t, rep, "diag-user", "diag-pass")
}

func TestDiagnoseSymmetricNATAndNoRelay(t *testing.T) {
	a, b := fakeSTUN(t, 40001, false), fakeSTUN(t, 40777, false)
	srv := fakeSignal(t, 200, turnCredsResp{URLs: []string{"stun:" + a, "stun:" + b}})
	rep := diagnoseWith(context.Background(), srv.URL, testDeps())
	if rep.UDP.State != "warn" || rep.UDP.Code != "symmetric" {
		t.Fatalf("expected symmetric NAT, got %+v", rep.UDP)
	}
	if rep.Turn.State != "warn" || rep.Turn.Code != "none" {
		t.Fatalf("expected missing relay warning, got %+v", rep.Turn)
	}
	assertNoLeak(t, rep)
}

func TestDiagnoseServerErrorFallsBackAndUDPTimeout(t *testing.T) {
	silent := fakeSTUN(t, 0, true)
	srv := fakeSignal(t, 500, turnCredsResp{})
	start := time.Now()
	rep := diagnoseWith(context.Background(), srv.URL, testDeps(silent))
	if rep.Server.State != "fail" || rep.Server.Code != "http_error" {
		t.Fatalf("expected http_error, got %+v", rep.Server)
	}
	if rep.Turn.State != "skip" || rep.UDP.State != "fail" || rep.UDP.Code != "blocked" {
		t.Fatalf("unexpected turn/udp: %+v", rep)
	}
	if time.Since(start) > 3*time.Second {
		t.Fatal("diagnosis must finish within its per-check timeouts")
	}
	assertNoLeak(t, rep)
}

func TestDiagnoseUnreachableServerAndBrokenRelay(t *testing.T) {
	rep := diagnoseWith(context.Background(), "http://127.0.0.1:1", testDeps(fakeSTUN(t, 40001, false)))
	if rep.Server.Code != "unreachable" || rep.UDP.Code != "reachable" {
		t.Fatalf("unexpected report: %+v", rep)
	}
	// A relay that rejects the credentials is reported as failed, never with its address.
	turnAddr := fakeTURN(t, "right-user", "right-pass")
	srv := fakeSignal(t, 200, turnCredsResp{URLs: []string{"turn:" + turnAddr}, Username: "wrong-user", Password: "nope"})
	rep = diagnoseWith(context.Background(), srv.URL, testDeps(fakeSTUN(t, 40001, false)))
	if rep.Turn.State != "fail" {
		t.Fatalf("expected relay failure, got %+v", rep.Turn)
	}
	assertNoLeak(t, rep, "wrong-user", "nope")
}

func TestDiagnoseTURNFallbackSucceedsWhenFirstURIFails(t *testing.T) {
	a, b := fakeSTUN(t, 40001, false), fakeSTUN(t, 40001, false)
	silentUDP := fakeSTUN(t, 0, true) // silently drops packets like a UDP-blocking firewall
	workingTURN := fakeTURN(t, "diag-user", "diag-pass")
	srv := fakeSignal(t, 200, turnCredsResp{
		URLs: []string{
			"stun:" + a,
			"stun:" + b,
			"turn:" + silentUDP + "?transport=udp",
			"turn:" + workingTURN + "?transport=udp",
		},
		Username: "diag-user",
		Password: "diag-pass",
	})
	rep := diagnoseWith(context.Background(), srv.URL, testDeps())
	if rep.Turn.State != "ok" {
		t.Fatalf("expected fallback TURN to succeed, got %+v", rep.Turn)
	}
	assertNoLeak(t, rep, "diag-user", "diag-pass")
}
