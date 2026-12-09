package lt

import (
	"context"
	"crypto/rand"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/pion/logging"
	"github.com/pion/stun/v4"
	"github.com/pion/turn/v5"
)

// DiagCheck is one on-demand connectivity probe result. It holds only a state, a short code and
// a duration: never an address, URL, credential or room identifier.
type DiagCheck struct {
	State string `json:"state"` // ok | warn | fail | skip
	Code  string `json:"code"`
	Ms    int64  `json:"ms"`
}

// DiagReport is the Listen Together connection check shown by the diagnostics panel.
type DiagReport struct {
	Server DiagCheck `json:"server"` // ok | slow | http_error | unreachable
	Turn   DiagCheck `json:"turn"`   // ok | none | fail | skip
	UDP    DiagCheck `json:"udp"`    // cone | symmetric | reachable | blocked
}

const (
	diagTotalTimeout = 8 * time.Second
	diagSlowServer   = 1500 * time.Millisecond
	diagSTUNTimeout  = 2500 * time.Millisecond
	diagTURNTimeout  = 3500 * time.Millisecond
)

// Public STUN servers probed when the signal server cannot hand out its own list.
var defaultDiagSTUN = []string{"stun.chat.bilibili.com:3478", "stun.hitv.com:3478", "stun.cloudflare.com:3478"}

type diagDeps struct {
	client       *http.Client
	fallbackSTUN []string
	stunTimeout  time.Duration
	turnTimeout  time.Duration
}

// Diagnose runs the on-demand server, TURN relay and UDP checks against signalURL (empty: the
// default server). It holds nothing open afterwards: every socket and allocation is closed.
func Diagnose(ctx context.Context, signalURL string) DiagReport {
	return diagnoseWith(ctx, signalURL, diagDeps{
		client:       newSignalHTTPClient(5 * time.Second),
		fallbackSTUN: defaultDiagSTUN,
		stunTimeout:  diagSTUNTimeout,
		turnTimeout:  diagTURNTimeout,
	})
}

func diagnoseWith(ctx context.Context, signalURL string, deps diagDeps) DiagReport {
	ctx, cancel := context.WithTimeout(ctx, diagTotalTimeout)
	defer cancel()
	base := strings.TrimRight(codeSignalURL(signalURL), "/")

	var rep DiagReport
	creds, server := diagServer(ctx, deps.client, base)
	rep.Server = server

	stunAddrs, turnURIs := splitICEURLs(creds.URLs)
	if len(stunAddrs) == 0 {
		stunAddrs = deps.fallbackSTUN
	}
	var wg sync.WaitGroup
	wg.Add(2)
	go func() { defer wg.Done(); rep.UDP = diagUDP(ctx, stunAddrs, deps.stunTimeout) }()
	go func() {
		defer wg.Done()
		switch {
		case server.State == "fail":
			rep.Turn = DiagCheck{State: "skip", Code: "skip"}
		case len(turnURIs) == 0 || creds.Username == "" || creds.Password == "":
			rep.Turn = DiagCheck{State: "warn", Code: "none"}
		default:
			rep.Turn = diagTURNAny(ctx, turnURIs, creds.Username, creds.Password, deps.turnTimeout)
		}
	}()
	wg.Wait()
	return rep
}

// diagSlot is a random, throwaway slot in the shape real rooms use (43 base64url chars).
func diagSlot() string {
	b := make([]byte, 32)
	_, _ = rand.Read(b)
	return base64.RawURLEncoding.EncodeToString(b)
}

func diagServer(ctx context.Context, client *http.Client, base string) (turnCredsResp, DiagCheck) {
	var creds turnCredsResp
	start := time.Now()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, base+"/turn-creds?slot="+diagSlot(), nil)
	if err != nil {
		return creds, DiagCheck{State: "fail", Code: "unreachable"}
	}
	resp, err := client.Do(req)
	ms := time.Since(start).Milliseconds()
	if err != nil {
		return creds, DiagCheck{State: "fail", Code: "unreachable", Ms: ms}
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return creds, DiagCheck{State: "fail", Code: "http_error", Ms: ms}
	}
	_ = json.NewDecoder(io.LimitReader(resp.Body, 8*1024)).Decode(&creds)
	if time.Since(start) > diagSlowServer {
		return creds, DiagCheck{State: "warn", Code: "slow", Ms: ms}
	}
	return creds, DiagCheck{State: "ok", Code: "ok", Ms: ms}
}

// splitICEURLs returns up to three distinct STUN host:port targets and every TURN URI.
func splitICEURLs(urls []string) (stunAddrs []string, turnURIs []*stun.URI) {
	seen := map[string]bool{}
	for _, raw := range urls {
		u, err := stun.ParseURI(strings.TrimSpace(raw))
		if err != nil {
			continue
		}
		hostPort := net.JoinHostPort(u.Host, strconv.Itoa(u.Port))
		switch u.Scheme {
		case stun.SchemeTypeSTUN, stun.SchemeTypeSTUNS:
			if !seen[hostPort] && len(stunAddrs) < 3 {
				seen[hostPort] = true
				stunAddrs = append(stunAddrs, hostPort)
			}
		case stun.SchemeTypeTURN, stun.SchemeTypeTURNS:
			turnURIs = append(turnURIs, u)
		}
	}
	return stunAddrs, turnURIs
}

// diagUDP sends a STUN Binding Request from one local UDP port to each server. Equal mapped ports
// mean an endpoint-independent (cone) mapping; different ones a symmetric NAT. Mapped IPs are
// decoded only to read the port and are dropped at once.
func diagUDP(ctx context.Context, servers []string, perServer time.Duration) DiagCheck {
	pc, err := net.ListenPacket("udp4", "0.0.0.0:0")
	if err != nil {
		return DiagCheck{State: "fail", Code: "blocked"}
	}
	defer pc.Close()
	start := time.Now()
	var ports []int
	var firstMs int64
	for _, s := range servers {
		if ctx.Err() != nil {
			break
		}
		port, ok := stunMappedPort(ctx, pc, s, perServer)
		if !ok {
			continue
		}
		if len(ports) == 0 {
			firstMs = time.Since(start).Milliseconds()
		}
		ports = append(ports, port)
		if len(ports) == 2 {
			break
		}
	}
	switch {
	case len(ports) == 0:
		return DiagCheck{State: "fail", Code: "blocked", Ms: time.Since(start).Milliseconds()}
	case len(ports) == 1:
		return DiagCheck{State: "ok", Code: "reachable", Ms: firstMs}
	case ports[0] != ports[1]:
		return DiagCheck{State: "warn", Code: "symmetric", Ms: firstMs}
	default:
		return DiagCheck{State: "ok", Code: "cone", Ms: firstMs}
	}
}

func stunMappedPort(ctx context.Context, pc net.PacketConn, server string, timeout time.Duration) (int, bool) {
	raddr, err := net.ResolveUDPAddr("udp4", server)
	if err != nil {
		return 0, false
	}
	msg, err := stun.Build(stun.TransactionID, stun.BindingRequest)
	if err != nil {
		return 0, false
	}
	if _, err := pc.WriteTo(msg.Raw, raddr); err != nil {
		return 0, false
	}
	deadline := time.Now().Add(timeout)
	if d, ok := ctx.Deadline(); ok && d.Before(deadline) {
		deadline = d
	}
	_ = pc.SetReadDeadline(deadline)
	buf := make([]byte, 1500)
	for {
		n, _, err := pc.ReadFrom(buf)
		if err != nil {
			return 0, false
		}
		res := &stun.Message{Raw: append([]byte(nil), buf[:n]...)}
		if res.Decode() != nil || res.TransactionID != msg.TransactionID {
			continue
		}
		var xor stun.XORMappedAddress
		if xor.GetFrom(res) == nil {
			return xor.Port, true
		}
		var mapped stun.MappedAddress
		if mapped.GetFrom(res) == nil {
			return mapped.Port, true
		}
		return 0, false
	}
}

// diagTURNAny races Allocate across up to 1 UDP TURN and 1 TCP/TLS TURN URI so a blocked
// UDP path does not mask a working TLS-443 fallback.
func diagTURNAny(ctx context.Context, uris []*stun.URI, user, pass string, timeout time.Duration) DiagCheck {
	if len(uris) == 1 {
		return diagTURN(ctx, uris[0], user, pass, timeout)
	}
	var udpPick, tlsPick, tcpPick *stun.URI
	for _, u := range uris {
		switch {
		case u.Scheme == stun.SchemeTypeTURNS && tlsPick == nil:
			tlsPick = u
		case u.Proto == stun.ProtoTypeTCP && tcpPick == nil:
			tcpPick = u
		case u.Scheme == stun.SchemeTypeTURN && u.Proto != stun.ProtoTypeTCP && udpPick == nil:
			udpPick = u
		}
	}
	var picked []*stun.URI
	if udpPick != nil {
		picked = append(picked, udpPick)
	}
	if tlsPick != nil {
		picked = append(picked, tlsPick)
	} else if tcpPick != nil {
		picked = append(picked, tcpPick)
	}
	if len(picked) == 0 {
		picked = uris[:2]
	} else if len(picked) == 1 && len(uris) > 1 {
		// Multiple URIs of the same protocol (e.g. redundant UDP endpoints): keep first two.
		picked = uris[:2]
	}
	uris = picked
	raceCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	results := make(chan DiagCheck, len(uris))
	for _, u := range uris {
		go func(target *stun.URI) {
			results <- diagTURN(raceCtx, target, user, pass, timeout)
		}(u)
	}
	var last DiagCheck
	for range uris {
		r := <-results
		if r.State == "ok" {
			cancel()
			return r
		}
		last = r
	}
	return last
}

// diagTURN performs one real Allocate against a single TURN URI and releases it immediately.
func diagTURN(ctx context.Context, u *stun.URI, user, pass string, timeout time.Duration) DiagCheck {
	start := time.Now()
	fail := func() DiagCheck { return DiagCheck{State: "fail", Code: "fail", Ms: time.Since(start).Milliseconds()} }
	tctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	addr := net.JoinHostPort(u.Host, strconv.Itoa(u.Port))

	var pc net.PacketConn
	switch {
	case u.Scheme == stun.SchemeTypeTURNS:
		d := tls.Dialer{Config: &tls.Config{ServerName: u.Host, MinVersion: tls.VersionTLS12}}
		c, err := d.DialContext(tctx, "tcp", addr)
		if err != nil {
			return fail()
		}
		pc = turn.NewSTUNConn(c)
	case u.Proto == stun.ProtoTypeTCP:
		var d net.Dialer
		c, err := d.DialContext(tctx, "tcp", addr)
		if err != nil {
			return fail()
		}
		pc = turn.NewSTUNConn(c)
	default:
		c, err := net.ListenPacket("udp4", "0.0.0.0:0")
		if err != nil {
			return fail()
		}
		pc = c
	}
	defer pc.Close()
	// Closing the socket on timeout unblocks any request still waiting.
	stop := context.AfterFunc(tctx, func() { _ = pc.Close() })
	defer stop()

	lf := logging.NewDefaultLoggerFactory()
	lf.DefaultLogLevel = logging.LogLevelError
	client, err := turn.NewClient(&turn.ClientConfig{
		STUNServerAddr: addr, TURNServerAddr: addr, Conn: pc,
		Username: user, Password: pass, LoggerFactory: lf,
	})
	if err != nil {
		return fail()
	}
	defer client.Close()
	if err := client.Listen(); err != nil {
		return fail()
	}
	relay, err := client.AllocateWithContext(tctx)
	if err != nil || relay == nil {
		if errors.Is(tctx.Err(), context.DeadlineExceeded) {
			return DiagCheck{State: "fail", Code: "fail", Ms: timeout.Milliseconds()}
		}
		return fail()
	}
	_ = relay.Close() // release the allocation right away; its address is never read
	return DiagCheck{State: "ok", Code: "ok", Ms: time.Since(start).Milliseconds()}
}
