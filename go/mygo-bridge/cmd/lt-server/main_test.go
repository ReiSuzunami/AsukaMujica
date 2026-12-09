package main

import (
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestEphemeralTURNCreds(t *testing.T) {
	secret := []byte("super-secret-turn-hmac-key")
	now := time.Unix(1_700_000_000, 0)

	user, pass := issueEphemeralTURNCred(secret, now, 3600)
	if user == "" || pass == "" {
		t.Fatal("empty ephemeral TURN credentials")
	}
	if key, ok := verifyEphemeralTURNCred(secret, "asuka.lt", user, now.Add(30*time.Minute)); !ok || len(key) == 0 {
		t.Fatal("expected valid unexpired TURN credential")
	}
	if _, ok := verifyEphemeralTURNCred(secret, "asuka.lt", user, now.Add(2*time.Hour)); ok {
		t.Fatal("expected expired TURN credential to be rejected")
	}
	if _, ok := verifyEphemeralTURNCred(secret, "asuka.lt", "malformed", now); ok {
		t.Fatal("expected malformed username to be rejected")
	}
}

func TestRelayPermissionHandlerDeniesPrivateByDefault(t *testing.T) {
	blocked := []string{
		"127.0.0.1",
		"::1",
		"10.0.0.5",
		"172.16.1.2",
		"192.168.1.6",
		"169.254.1.1",
		"fe80::1",
		"fc00::1",
		"224.0.0.1",
		"0.0.0.0",
		"100.64.0.1",
	}
	for _, s := range blocked {
		if isRelayPeerAllowed(net.ParseIP(s), false) {
			t.Errorf("expected private/special IP %s to be denied by default", s)
		}
	}
	if isRelayPeerAllowed(net.ParseIP("203.0.113.10"), false, net.ParseIP("203.0.113.10")) {
		t.Error("expected self relayIP to be denied")
	}
	allowed := []string{"1.1.1.1", "8.8.8.8", "2606:4700:4700::1111"}
	for _, s := range allowed {
		if !isRelayPeerAllowed(net.ParseIP(s), false) {
			t.Errorf("expected public IP %s to be allowed", s)
		}
	}
	if !isRelayPeerAllowed(net.ParseIP("192.168.1.6"), true) {
		t.Error("expected private IP allowed when allowPrivate=true")
	}
}

func TestSignalHubTTLAndCapacity(t *testing.T) {
	hub := newSignalHub(50*time.Millisecond, 2)
	seq1, ok := hub.set("slot1", "offer", []byte("o1"))
	if !ok || seq1 <= 0 {
		t.Fatalf("slot1 set failed: seq=%d ok=%v", seq1, ok)
	}
	if _, ok := hub.set("slot2", "offer", []byte("o2")); !ok {
		t.Fatal("slot2 set failed")
	}
	if _, ok := hub.set("slot3", "offer", []byte("o3")); ok {
		t.Fatal("expected capacity limit to reject slot3")
	}

	// Wait for TTL expiry -> sweep frees capacity for slot3.
	time.Sleep(60 * time.Millisecond)
	seq3, ok := hub.set("slot3", "offer", []byte("o3"))
	if !ok || seq3 <= seq1 {
		t.Fatalf("expected expired slots to be swept and seq monotonic: seq1=%d seq3=%d ok=%v", seq1, seq3, ok)
	}
}

func TestGetDoesNotAllocateSlotAndHandlesTTLReset(t *testing.T) {
	hub := newSignalHub(40*time.Millisecond, 2)
	// GET on missing slot must not consume slot capacity.
	if _, _, ok := hub.wait(nil, "missing", "offer", 0, 15*time.Millisecond); ok {
		t.Fatal("expected timeout on missing slot")
	}
	hub.mu.Lock()
	if len(hub.slots) != 0 || len(hub.waiters) != 0 {
		hub.mu.Unlock()
		t.Fatalf("GET leaked state: slots=%d waiters=%d", len(hub.slots), len(hub.waiters))
	}
	hub.mu.Unlock()

	// Slot expires and is recreated -> server seq strictly advances so client polling after=firstSeq wakes up immediately!
	firstSeq, ok := hub.set("s1", "offer", []byte(`{"ufrag":"old"}`))
	if !ok {
		t.Fatal("first set failed")
	}
	time.Sleep(50 * time.Millisecond)
	hub.mu.Lock()
	hub.sweepLocked(time.Now())
	hub.mu.Unlock()

	secondSeq, ok := hub.set("s1", "offer", []byte(`{"ufrag":"new"}`))
	if !ok || secondSeq == firstSeq {
		t.Fatalf("recreated slot must get distinct seq: first=%d second=%d", firstSeq, secondSeq)
	}
	body, seq, ok := hub.wait(nil, "s1", "offer", firstSeq, 50*time.Millisecond)
	if !ok || seq != secondSeq || string(body) != `{"ufrag":"new"}` {
		t.Fatalf("expected recreated slot to return immediately: ok=%v seq=%d body=%s", ok, seq, body)
	}
}

func TestTurnCredsAndCodeHandlers(t *testing.T) {
	hub := newSignalHub(time.Minute, 16)
	srv := httptest.NewServer(newHTTPHandler(hub, []byte("secret"), "turn:1.2.3.4:3478?transport=udp", 50*time.Millisecond, "CF-Connecting-IP"))
	defer srv.Close()

	resp, err := http.Post(srv.URL+"/turn-creds", "application/json", nil)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 without slot, got %d", resp.StatusCode)
	}

	validSlot := strings.Repeat("a", 43)
	for i := 0; i < turnCredRatePerMin; i++ {
		r, err := http.Post(srv.URL+"/turn-creds?slot="+validSlot, "application/json", nil)
		if err != nil {
			t.Fatal(err)
		}
		r.Body.Close()
		if r.StatusCode != http.StatusOK {
			t.Fatalf("req %d expected 200, got %d", i, r.StatusCode)
		}
	}
	r, err := http.Post(srv.URL+"/turn-creds?slot="+validSlot, "application/json", nil)
	if err != nil {
		t.Fatal(err)
	}
	r.Body.Close()
	if r.StatusCode != http.StatusTooManyRequests {
		t.Fatalf("expected 429 after rate limit, got %d", r.StatusCode)
	}

	// Sealed 6-char room code slot: POST -> GET -> DELETE respecting trusted proxy header.
	postReq, _ := http.NewRequest(http.MethodPost, srv.URL+"/code/"+validSlot, strings.NewReader(`{"v":1,"n":"abcd","c":"efgh"}`))
	postReq.Header.Set("CF-Connecting-IP", "198.51.100.10")
	postResp, err := http.DefaultClient.Do(postReq)
	if err != nil {
		t.Fatal(err)
	}
	postResp.Body.Close()
	if postResp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on code POST, got %d", postResp.StatusCode)
	}
	// A live slot is never overwritten by a second writer.
	dupResp, err := http.Post(srv.URL+"/code/"+validSlot, "application/json", strings.NewReader(`{"v":2}`))
	if err != nil {
		t.Fatal(err)
	}
	dupResp.Body.Close()
	if dupResp.StatusCode != http.StatusConflict {
		t.Fatalf("expected 409 on overwriting a live code slot, got %d", dupResp.StatusCode)
	}
	getResp, err := http.Get(srv.URL + "/code/" + validSlot)
	if err != nil {
		t.Fatal(err)
	}
	getResp.Body.Close()
	if getResp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on code GET, got %d", getResp.StatusCode)
	}
	delReq, _ := http.NewRequest(http.MethodDelete, srv.URL+"/code/"+validSlot, nil)
	delResp, err := http.DefaultClient.Do(delReq)
	if err != nil {
		t.Fatal(err)
	}
	delResp.Body.Close()
	if delResp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on code DELETE, got %d", delResp.StatusCode)
	}
	goneResp, err := http.Get(srv.URL + "/code/" + validSlot)
	if err != nil {
		t.Fatal(err)
	}
	goneResp.Body.Close()
	if goneResp.StatusCode != http.StatusNotFound {
		t.Fatalf("expected 404 after code DELETE, got %d", goneResp.StatusCode)
	}
}
