package lt

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestJoinURLRoundTripAndValidation(t *testing.T) {
	id, err := GenerateIdentity(AlgMLDSA44)
	if err != nil {
		t.Fatal(err)
	}
	secret := []byte("0123456789abcdef")
	u := FormatJoinURL(secret, id.PeerID, "https://lt.example.com")
	gotSec, gotPeer, gotSrv, err := ParseJoinURL(u)
	if err != nil {
		t.Fatalf("ParseJoinURL failed: %v", err)
	}
	if string(gotSec) != string(secret) || gotPeer != id.PeerID || gotSrv != "https://lt.example.com" {
		t.Fatalf("mismatch: sec=%q peer=%q srv=%q", gotSec, gotPeer, gotSrv)
	}

	for _, bad := range []string{
		"https://evil.example/jam/join?r=abc&p=" + id.PeerID,
		"mygo-music://lt/join?r=MDEyMzQ1Njc4OWFiY2RlZg&p=" + id.PeerID,
		"mygo-music://jam/join?r=short&p=" + id.PeerID,
		"mygo-music://jam/join?r=MDEyMzQ1Njc4OWFiY2RlZg",
		"mygo-music://jam/join?r=MDEyMzQ1Njc4OWFiY2RlZg&p=tooshort",
	} {
		if _, _, _, err := ParseJoinURL(bad); err == nil {
			t.Errorf("expected ParseJoinURL to reject %q", bad)
		}
	}
	// Verify ParseJoinURL never leaks raw invite secret in parse errors.
	if _, _, _, err := ParseJoinURL("://bad\x7furl?r=SUPERSECRET"); err == nil || strings.Contains(err.Error(), "SUPERSECRET") {
		t.Fatalf("ParseJoinURL leaked secret or succeeded: %v", err)
	}
}

func TestClockSyncMinRTTConvergence(t *testing.T) {
	clk := NewMonotonicClock()
	cs := NewClockSync(clk, false)

	// True host offset = +5000 ms; noisy 80ms RTT sample followed by clean 20ms RTT sample.
	rtt1, off1 := cs.RecordPong(1000, 6040, 1080) // rtt=80, off=6040-1040=5000
	if rtt1 != 80 || off1 != 5000 {
		t.Fatalf("sample 1: got rtt=%d off=%d", rtt1, off1)
	}
	// Noisy asymmetric sample (rtt=120) must NOT override lower-RTT best.
	rtt2, off2 := cs.RecordPong(2000, 7200, 2120) // rtt=120, off=5140
	if rtt2 != 80 || off2 != 5000 {
		t.Fatalf("noisy sample should not replace min-RTT best: got rtt=%d off=%d", rtt2, off2)
	}
	// Tighter sample (rtt=20) becomes new best.
	rtt3, off3 := cs.RecordPong(3000, 8012, 3020) // rtt=20, off=5002
	if rtt3 != 20 || off3 != 5002 {
		t.Fatalf("tight sample should become new best: got rtt=%d off=%d", rtt3, off3)
	}
}

func TestReAdmissionAllowsSameGuestRejectsDifferentGuest(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	hostID, _ := GenerateIdentity(AlgMLDSA44)
	guest1, _ := GenerateIdentity(AlgMLDSA44)
	guest2, _ := GenerateIdentity(AlgMLDSA44)
	secret := []byte("readmit-secret-16")

	// 1. Same guestPeerId re-admits cleanly.
	{
		hICE, gICE, hAg, gAg := mustPairLoopbackICE(t, ctx)
		var wg sync.WaitGroup
		var hSess, gSess *PeerSession
		var hErr, gErr error
		wg.Add(2)
		go func() {
			defer wg.Done()
			hSess, hErr = AcceptQUICOverICE(ctx, hAg, hICE, hostID, secret, guest1.PeerID)
		}()
		go func() {
			defer wg.Done()
			gSess, gErr = DialQUICOverICE(ctx, gAg, gICE, guest1, hostID.PeerID, secret)
		}()
		wg.Wait()
		if hSess != nil {
			_ = hSess.Close()
		}
		if gSess != nil {
			_ = gSess.Close()
		}
		if hErr != nil || gErr != nil {
			t.Fatalf("same guest re-admission failed: hErr=%v gErr=%v", hErr, gErr)
		}
	}

	// 2. Different guestPeerId is rejected even with valid roomSecret.
	{
		subCtx, subCancel := context.WithTimeout(ctx, 3*time.Second)
		hICE, gICE, hAg, gAg := mustPairLoopbackICE(t, subCtx)
		var wg sync.WaitGroup
		var hErr, gErr error
		wg.Add(2)
		go func() {
			defer wg.Done()
			s, err := AcceptQUICOverICE(subCtx, hAg, hICE, hostID, secret, guest1.PeerID)
			if s != nil {
				_ = s.Close()
			}
			hErr = err
		}()
		go func() {
			defer wg.Done()
			s, err := DialQUICOverICE(subCtx, gAg, gICE, guest2, hostID.PeerID, secret)
			if s != nil {
				_ = s.Close()
			}
			gErr = err
		}()
		wg.Wait()
		subCancel()
		if hErr == nil || gErr == nil {
			t.Fatalf("expected second guest to be rejected when slot bound to guest1: hErr=%v gErr=%v", hErr, gErr)
		}
	}
}

func TestControlChannelOrderedFrames(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	hostSess, guestSess := setupPairedSessions(t, ctx)

	var hCtrl, gCtrl *ControlChannel
	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		st, err := hostSess.Conn.OpenStreamSync(ctx)
		if err != nil {
			t.Errorf("open ctrl: %v", err)
			return
		}
		hCtrl = NewControlChannel(st)
		// Send initial frame to flush QUIC stream creation onto the wire.
		if err := hCtrl.Send(WireMsg{Type: "snapshot", Payload: json.RawMessage(`{"rev":1,"phase":"empty"}`)}); err != nil {
			t.Errorf("send frame 1: %v", err)
		}
	}()
	go func() {
		defer wg.Done()
		st, err := guestSess.Conn.AcceptStream(ctx)
		if err != nil {
			t.Errorf("accept ctrl: %v", err)
			return
		}
		gCtrl = NewControlChannel(st)
	}()
	wg.Wait()
	if hCtrl == nil || gCtrl == nil {
		t.Fatal("control channel setup failed")
	}

	got := make(chan WireMsg, 4)
	go func() {
		_ = gCtrl.ReadLoop(ctx, func(m WireMsg) { got <- m })
	}()

	if err := hCtrl.Send(WireMsg{Type: "ack", ReqID: "r1", Payload: json.RawMessage(`{"acceptedIds":["i1"]}`)}); err != nil {
		t.Fatal(err)
	}

	m1 := <-got
	m2 := <-got
	if m1.Type != "snapshot" || m2.Type != "ack" || m2.ReqID != "r1" {
		t.Fatalf("unexpected wire messages: %+v %+v", m1, m2)
	}
}

func TestManagerLifecycleAndBlobEvents(t *testing.T) {
	// Minimal in-memory signaling server on loopback HTTP.
	type slotData struct {
		mu     sync.Mutex
		offer  []byte
		answer []byte
		notify chan struct{}
	}
	var slotsMu sync.Mutex
	slots := map[string]*slotData{}
	getSlot := func(k string) *slotData {
		slotsMu.Lock()
		defer slotsMu.Unlock()
		if s, ok := slots[k]; ok {
			return s
		}
		s := &slotData{notify: make(chan struct{})}
		slots[k] = s
		return s
	}

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		parts := strings.Split(strings.TrimPrefix(r.URL.Path, "/slot/"), "/")
		if len(parts) != 2 {
			w.WriteHeader(404)
			return
		}
		sd := getSlot(parts[0])
		if r.Method == http.MethodPost {
			b, _ := io.ReadAll(r.Body)
			sd.mu.Lock()
			if parts[1] == "offer" {
				sd.offer = b
			} else {
				sd.answer = b
			}
			close(sd.notify)
			sd.notify = make(chan struct{})
			sd.mu.Unlock()
			w.WriteHeader(204)
			return
		}
		for {
			sd.mu.Lock()
			var b []byte
			if parts[1] == "offer" {
				b = sd.offer
			} else {
				b = sd.answer
			}
			ch := sd.notify
			sd.mu.Unlock()
			if len(b) > 0 {
				_, _ = w.Write(b)
				return
			}
			select {
			case <-ch:
			case <-r.Context().Done():
				return
			case <-time.After(5 * time.Second):
				w.WriteHeader(408)
				return
			}
		}
	}))
	defer srv.Close()

	hostMgr := NewManager()
	guestMgr := NewManager()

	hostConnected := make(chan struct{}, 1)
	guestConnected := make(chan struct{}, 1)
	guestGotWire := make(chan map[string]any, 4)
	guestBlobDone := make(chan map[string]any, 4)

	hostMgr.SetEventCallback(func(ev map[string]any) {
		if ev["type"] == "room.connected" {
			select {
			case hostConnected <- struct{}{}:
			default:
			}
		}
	})
	guestMgr.SetEventCallback(func(ev map[string]any) {
		switch ev["type"] {
		case "room.connected":
			select {
			case guestConnected <- struct{}{}:
			default:
			}
		case "wire.msg":
			guestGotWire <- ev
		case "blob.progress":
			if ev["state"] == "done" {
				guestBlobDone <- ev
			}
		}
	})

	hostCache := t.TempDir()
	guestCache := t.TempDir()

	createReq, _ := json.Marshal(map[string]any{
		"cacheDir":  hostCache,
		"signalUrl": srv.URL,
	})
	createResAny, err := hostMgr.Call("create_room", createReq)
	if err != nil {
		t.Fatal(err)
	}
	createRes := createResAny.(map[string]any)
	hostRoomID := createRes["roomId"].(string)
	joinURL := createRes["joinUrl"].(string)

	joinReq, _ := json.Marshal(map[string]any{
		"cacheDir": guestCache,
		"joinUrl":  joinURL,
	})
	joinResAny, err := guestMgr.Call("join_room", joinReq)
	if err != nil {
		t.Fatal(err)
	}
	guestRoomID := joinResAny.(map[string]any)["roomId"].(string)

	select {
	case <-hostConnected:
	case <-time.After(10 * time.Second):
		t.Fatal("host did not connect")
	}
	select {
	case <-guestConnected:
	case <-time.After(10 * time.Second):
		t.Fatal("guest did not connect")
	}

	// Send control frame host -> guest.
	sendReq, _ := json.Marshal(map[string]any{
		"roomId":  hostRoomID,
		"type":    "snapshot",
		"payload": map[string]any{"rev": 1, "phase": "playing"},
	})
	if _, err := hostMgr.Call("send_control", sendReq); err != nil {
		t.Fatal(err)
	}
	select {
	case ev := <-guestGotWire:
		if ev["msgType"] != "snapshot" {
			t.Fatalf("unexpected wire event: %+v", ev)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("guest did not receive snapshot wire.msg")
	}

	// Register source blob on host and pull on guest.
	srcFile := filepath.Join(hostCache, "src_audio.bin")
	payload := []byte("phase1-end-to-end-audio-bytes")
	if err := os.WriteFile(srcFile, payload, 0o600); err != nil {
		t.Fatal(err)
	}
	regReq, _ := json.Marshal(map[string]any{
		"roomId": hostRoomID, "blobId": "b_p1", "path": srcFile, "mime": "audio/mpeg",
	})
	if _, err := hostMgr.Call("blob_register", regReq); err != nil {
		t.Fatal(err)
	}
	progReq, _ := json.Marshal(map[string]any{
		"roomId": hostRoomID, "blobId": "b_p1", "writtenBytes": len(payload), "state": "done",
	})
	if _, err := hostMgr.Call("blob_progress", progReq); err != nil {
		t.Fatal(err)
	}

	pullReq, _ := json.Marshal(map[string]any{
		"roomId": guestRoomID, "blobId": "b_p1", "expectedLength": len(payload),
	})
	if _, err := guestMgr.Call("blob_pull", pullReq); err != nil {
		t.Fatal(err)
	}
	select {
	case ev := <-guestBlobDone:
		gotBytes, err := os.ReadFile(ev["path"].(string))
		if err != nil || string(gotBytes) != string(payload) {
			t.Fatalf("pulled blob mismatch: err=%v got=%q", err, string(gotBytes))
		}
	case <-time.After(5 * time.Second):
		t.Fatal("guest blob_pull did not finish")
	}

	// Clean leave removes temp room directory asynchronously.
	_, _ = guestMgr.Call("leave_room", nil)
	_, _ = hostMgr.Call("leave_room", nil)
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if _, err := os.Stat(filepath.Join(guestCache, "lt", guestRoomID)); os.IsNotExist(err) {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	if _, err := os.Stat(filepath.Join(guestCache, "lt", guestRoomID)); !os.IsNotExist(err) {
		t.Errorf("expected guest room temp dir removed on leave")
	}
}
