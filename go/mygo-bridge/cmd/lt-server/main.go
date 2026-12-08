package main

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha1"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/pion/logging"
	"github.com/pion/turn/v5"
)

const (
	defaultSlotTTL     = 15 * time.Minute
	defaultMaxSlots    = 4096
	maxSlotWaiters     = 8192
	maxSignalBodyBytes = 32 * 1024
	turnCredTTLSeconds = 3600
	longPollMaxWait    = 15 * time.Second
	turnCredRatePerMin = 12
)

var cgnatPrefix = netip.MustParsePrefix("100.64.0.0/10")

type versionedPayload struct {
	seq  int64
	body []byte
}

type slotState struct {
	offer   versionedPayload
	answer  versionedPayload
	updated time.Time
	notify  chan struct{}
}

type waiterEntry struct {
	ch    chan struct{}
	count int
}

type signalHub struct {
	mu       sync.Mutex
	slots    map[string]*slotState
	waiters  map[string]*waiterEntry
	ttl      time.Duration
	maxSlots int
	seqGen   atomic.Int64
}

func newSignalHub(ttl time.Duration, maxSlots int) *signalHub {
	if ttl <= 0 {
		ttl = defaultSlotTTL
	}
	if maxSlots <= 0 {
		maxSlots = defaultMaxSlots
	}
	h := &signalHub{
		slots:    make(map[string]*slotState),
		waiters:  make(map[string]*waiterEntry),
		ttl:      ttl,
		maxSlots: maxSlots,
	}
	// Monotonic server-generation sequence prevents 1 -> 1 cursor collisions across TTL resets or restarts.
	h.seqGen.Store(time.Now().UnixMicro())
	return h
}

func (h *signalHub) sweepLocked(now time.Time) {
	for k, st := range h.slots {
		if now.Sub(st.updated) > h.ttl {
			delete(h.slots, k)
		}
	}
}

func (h *signalHub) startSweeper(stop <-chan struct{}) {
	tk := time.NewTicker(time.Minute)
	defer tk.Stop()
	for {
		select {
		case <-tk.C:
			h.mu.Lock()
			h.sweepLocked(time.Now())
			h.mu.Unlock()
		case <-stop:
			return
		}
	}
}

func (h *signalHub) set(slot, kind string, body []byte) (int64, bool) {
	now := time.Now()
	h.mu.Lock()
	defer h.mu.Unlock()
	st, ok := h.slots[slot]
	if !ok {
		if len(h.slots) >= h.maxSlots {
			h.sweepLocked(now)
			if len(h.slots) >= h.maxSlots {
				return 0, false
			}
		}
		st = &slotState{updated: now, notify: make(chan struct{})}
		h.slots[slot] = st
	}
	seq := h.seqGen.Add(1)
	if kind == "offer" {
		st.offer.seq = seq
		st.offer.body = append([]byte(nil), body...)
	} else {
		st.answer.seq = seq
		st.answer.body = append([]byte(nil), body...)
	}
	st.updated = now
	close(st.notify)
	st.notify = make(chan struct{})
	if w, wok := h.waiters[slot]; wok {
		close(w.ch)
		delete(h.waiters, slot)
	}
	return seq, true
}

func (h *signalHub) wait(done <-chan struct{}, slot, kind string, afterSeq int64, timeout time.Duration) ([]byte, int64, bool) {
	if afterSeq < 0 {
		afterSeq = 0
	}
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	for {
		h.mu.Lock()
		st, ok := h.slots[slot]
		if ok {
			var vp versionedPayload
			if kind == "offer" {
				vp = st.offer
			} else {
				vp = st.answer
			}
			ch := st.notify
			h.mu.Unlock()
			// Return whenever server seq differs from afterSeq (handles both normal advance and TTL-reset seq < afterSeq).
			if vp.seq != afterSeq && len(vp.body) > 0 {
				return vp.body, vp.seq, true
			}
			select {
			case <-ch:
			case <-done:
				return nil, 0, false
			case <-timer.C:
				return nil, 0, false
			}
			continue
		}
		// Never allocate a slot on GET (prevents 4096-GET capacity exhaustion DoS).
		w, wok := h.waiters[slot]
		if !wok {
			if len(h.waiters) >= maxSlotWaiters {
				h.mu.Unlock()
				return nil, 0, false
			}
			w = &waiterEntry{ch: make(chan struct{})}
			h.waiters[slot] = w
		}
		w.count++
		ch := w.ch
		h.mu.Unlock()

		releaseWaiter := func() {
			h.mu.Lock()
			if cur, exists := h.waiters[slot]; exists && cur == w {
				cur.count--
				if cur.count <= 0 {
					delete(h.waiters, slot)
				}
			}
			h.mu.Unlock()
		}

		select {
		case <-ch:
			releaseWaiter()
		case <-done:
			releaseWaiter()
			return nil, 0, false
		case <-timer.C:
			releaseWaiter()
			return nil, 0, false
		}
	}
}

// issueEphemeralTURNCred generates RFC-style time-limited TURN REST credentials:
// username = "<unixExpiry>:lt", password = base64(HMAC-SHA1(secret, username)).
func issueEphemeralTURNCred(secret []byte, now time.Time, ttlSeconds int64) (string, string) {
	username := fmt.Sprintf("%d:lt", now.Unix()+ttlSeconds)
	mac := hmac.New(sha1.New, secret)
	mac.Write([]byte(username))
	password := base64.StdEncoding.EncodeToString(mac.Sum(nil))
	return username, password
}

func verifyEphemeralTURNCred(secret []byte, realm, username string, now time.Time) ([]byte, bool) {
	parts := strings.SplitN(username, ":", 2)
	if len(parts) != 2 {
		return nil, false
	}
	exp, err := strconv.ParseInt(parts[0], 10, 64)
	if err != nil || exp < now.Unix() {
		return nil, false
	}
	mac := hmac.New(sha1.New, secret)
	mac.Write([]byte(username))
	password := base64.StdEncoding.EncodeToString(mac.Sum(nil))
	return turn.GenerateAuthKey(username, realm, password), true
}

// isRelayPeerAllowed prevents lt-server from acting as an open SSRF/LAN relay by
// denying loopback, link-local, multicast, unspecified, RFC1918/ULA, CGNAT, and self-relay targets.
func isRelayPeerAllowed(peerIP net.IP, allowPrivate bool, selfRelayIP ...net.IP) bool {
	if peerIP == nil {
		return false
	}
	addr, ok := netip.AddrFromSlice(peerIP)
	if !ok {
		return false
	}
	addr = addr.Unmap()
	if addr.IsUnspecified() || addr.IsMulticast() || addr.IsLinkLocalUnicast() || addr.IsLinkLocalMulticast() {
		return false
	}
	if !allowPrivate {
		if addr.IsLoopback() || addr.IsPrivate() || cgnatPrefix.Contains(addr) {
			return false
		}
		for _, selfIP := range selfRelayIP {
			if selfAddr, sok := netip.AddrFromSlice(selfIP); sok && selfAddr.Unmap() == addr {
				return false
			}
		}
	}
	return true
}

type ipRateLimiter struct {
	mu    sync.Mutex
	limit int
	hits  map[string][]time.Time
}

func newIPRateLimiter(limitPerMin int) *ipRateLimiter {
	return &ipRateLimiter{limit: limitPerMin, hits: make(map[string][]time.Time)}
}

func (rl *ipRateLimiter) allow(ip string, now time.Time) bool {
	rl.mu.Lock()
	defer rl.mu.Unlock()
	cutoff := now.Add(-time.Minute)
	if len(rl.hits) > 16384 {
		for k, ts := range rl.hits {
			if len(ts) == 0 || ts[len(ts)-1].Before(cutoff) {
				delete(rl.hits, k)
			}
		}
	}
	ts := rl.hits[ip]
	kept := ts[:0]
	for _, t := range ts {
		if !t.Before(cutoff) {
			kept = append(kept, t)
		}
	}
	if len(kept) >= rl.limit {
		rl.hits[ip] = kept
		return false
	}
	rl.hits[ip] = append(kept, now)
	return true
}

func clientIPFromRequest(r *http.Request, trustProxyHeader string) string {
	if h := strings.TrimSpace(trustProxyHeader); h != "" {
		if raw := strings.TrimSpace(r.Header.Get(h)); raw != "" {
			first := strings.TrimSpace(strings.Split(raw, ",")[0])
			if first != "" {
				return first
			}
		}
	}
	ip, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return ip
}

func newHTTPHandler(hub *signalHub, turnSecret []byte, turnPublicURL string, pollWait time.Duration, trustProxyHeader string, mailboxes ...*mailboxHub) http.Handler {
	limiter := newIPRateLimiter(turnCredRatePerMin)
	mux := http.NewServeMux()
	if len(mailboxes) > 0 && mailboxes[0] != nil {
		mountMailboxHandler(mux, mailboxes[0], pollWait, trustProxyHeader)
	}
	mux.HandleFunc("/health", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{"ok": true})
	})
	mux.HandleFunc("/turn-creds", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
			return
		}
		slot := strings.TrimSpace(r.URL.Query().Get("slot"))
		if len(slot) != 43 {
			http.Error(w, "missing valid slot", http.StatusBadRequest)
			return
		}
		ip := clientIPFromRequest(r, trustProxyHeader)
		if !limiter.allow(ip, time.Now()) {
			http.Error(w, "rate limited", http.StatusTooManyRequests)
			return
		}
		user, pass := issueEphemeralTURNCred(turnSecret, time.Now(), turnCredTTLSeconds)
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"urls": []string{turnPublicURL}, "username": user, "password": pass, "ttl": turnCredTTLSeconds,
		})
	})
	mux.HandleFunc("/slot/", func(w http.ResponseWriter, r *http.Request) {
		parts := strings.Split(strings.TrimPrefix(r.URL.Path, "/slot/"), "/")
		if len(parts) != 2 || len(parts[0]) != 43 || (parts[1] != "offer" && parts[1] != "answer") {
			http.Error(w, "bad path", http.StatusBadRequest)
			return
		}
		slot, kind := parts[0], parts[1]
		switch r.Method {
		case http.MethodPost:
			body, err := io.ReadAll(io.LimitReader(r.Body, maxSignalBodyBytes+1))
			if err != nil || len(body) == 0 || len(body) > maxSignalBodyBytes {
				http.Error(w, "bad body", http.StatusBadRequest)
				return
			}
			seq, ok := hub.set(slot, kind, body)
			if !ok {
				http.Error(w, "capacity exceeded", http.StatusServiceUnavailable)
				return
			}
			w.Header().Set("Content-Type", "application/json")
			w.Header().Set("X-LT-Seq", strconv.FormatInt(seq, 10))
			_ = json.NewEncoder(w).Encode(map[string]any{"seq": seq})
		case http.MethodGet:
			afterSeq, _ := strconv.ParseInt(r.URL.Query().Get("after"), 10, 64)
			data, seq, ok := hub.wait(r.Context().Done(), slot, kind, afterSeq, pollWait)
			if !ok {
				if r.Context().Err() != nil {
					return
				}
				http.Error(w, "timeout", http.StatusRequestTimeout)
				return
			}
			w.Header().Set("Content-Type", "application/json")
			w.Header().Set("X-LT-Seq", strconv.FormatInt(seq, 10))
			_, _ = w.Write(data)
		default:
			http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		}
	})
	return mux
}

func main() {
	httpAddr := flag.String("http-addr", "0.0.0.0:18080", "signaling HTTP listen address")
	turnAddr := flag.String("turn-addr", "0.0.0.0:3478", "UDP TURN listen address")
	relayIP := flag.String("relay-ip", "", "public IP advertised by UDP TURN (required in production)")
	turnPublicURL := flag.String("turn-public-url", "", "public turn:host:port?transport=udp URI advertised by /turn-creds")
	turnRealm := flag.String("turn-realm", "asuka.lt", "TURN realm")
	turnSecretHex := flag.String("turn-secret", os.Getenv("LT_TURN_SECRET"), "HMAC secret for ephemeral TURN credentials (random per-process if omitted)")
	allowPrivateRelay := flag.Bool("allow-private-relay", false, "allow relaying to private/loopback peer IPs (dev/emulator only)")
	trustProxyHeader := flag.String("trust-proxy-header", os.Getenv("LT_TRUST_PROXY_HEADER"), "optional trusted proxy IP header (e.g. CF-Connecting-IP or X-Forwarded-For)")
	flag.Parse()

	if *relayIP == "" {
		*relayIP = "127.0.0.1"
		log.Printf("WARN: -relay-ip unset; defaulting to 127.0.0.1 (dev only)")
	}
	if *turnPublicURL == "" {
		_, port, _ := net.SplitHostPort(*turnAddr)
		if port == "" {
			port = "3478"
		}
		*turnPublicURL = fmt.Sprintf("turn:%s:%s?transport=udp", *relayIP, port)
	}

	var turnSecret []byte
	if *turnSecretHex != "" {
		turnSecret = []byte(*turnSecretHex)
	} else {
		buf := make([]byte, 32)
		_, _ = rand.Read(buf)
		turnSecret = []byte(hex.EncodeToString(buf))
		log.Printf("INFO: generated ephemeral per-process TURN HMAC secret")
	}

	udpConn, err := net.ListenPacket("udp4", *turnAddr)
	if err != nil {
		log.Fatalf("listen UDP TURN %s: %v", *turnAddr, err)
	}
	defer udpConn.Close()

	lf := logging.NewDefaultLoggerFactory()
	lf.DefaultLogLevel = logging.LogLevelWarn

	turnSrv, err := turn.NewServer(turn.ServerConfig{
		Realm: *turnRealm,
		AuthHandler: func(ra *turn.RequestAttributes) (string, []byte, bool) {
			if ra.Realm != *turnRealm {
				return "", nil, false
			}
			key, ok := verifyEphemeralTURNCred(turnSecret, ra.Realm, ra.Username, time.Now())
			if !ok {
				return "", nil, false
			}
			return ra.Username, key, true
		},
		PacketConnConfigs: []turn.PacketConnConfig{
			{
				PacketConn: udpConn,
				RelayAddressGenerator: &turn.RelayAddressGeneratorStatic{
					RelayAddress: net.ParseIP(*relayIP),
					Address:      "0.0.0.0",
				},
				PermissionHandler: func(_ net.Addr, peerIP net.IP) bool {
					return isRelayPeerAllowed(peerIP, *allowPrivateRelay, net.ParseIP(*relayIP))
				},
			},
		},
		LoggerFactory: lf,
	})
	if err != nil {
		log.Fatalf("start TURN server: %v", err)
	}
	defer turnSrv.Close()

	hub := newSignalHub(defaultSlotTTL, defaultMaxSlots)
	mbHub := newMailboxHub(mailboxTTL, maxMailboxes)
	stopSweep := make(chan struct{})
	defer close(stopSweep)
	go hub.startSweeper(stopSweep)
	go mbHub.startSweeper(stopSweep)

	httpSrv := &http.Server{
		Addr:              *httpAddr,
		Handler:           newHTTPHandler(hub, turnSecret, *turnPublicURL, longPollMaxWait, *trustProxyHeader, mbHub),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second,
		WriteTimeout:      longPollMaxWait + 10*time.Second,
		IdleTimeout:       60 * time.Second,
	}
	go func() {
		log.Printf("lt-server listening: http=%s turn=%s relayIP=%s allowPrivate=%v", *httpAddr, *turnAddr, *relayIP, *allowPrivateRelay)
		if err := httpSrv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
			log.Fatalf("http serve: %v", err)
		}
	}()

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	sig := <-sigCh
	fmt.Fprintf(os.Stderr, "lt-server shutting down (%v)\n", sig)
	_ = httpSrv.Close()
}
