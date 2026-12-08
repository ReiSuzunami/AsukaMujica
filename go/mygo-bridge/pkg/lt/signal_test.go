package lt

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestLateJoinAfterLongPollTimeoutsAndGuestSeatRelease(t *testing.T) {
	// Versioned signaling server mirroring lt-server (?after=<seq>, X-LT-Seq, 80ms 408 timeout).
	type slotData struct {
		mu        sync.Mutex
		offerSeq  int64
		offer     []byte
		answerSeq int64
		answer    []byte
		notify    chan struct{}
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
			var seq int64
			if parts[1] == "offer" {
				sd.offerSeq++
				sd.offer = b
				seq = sd.offerSeq
			} else {
				sd.answerSeq++
				sd.answer = b
				seq = sd.answerSeq
			}
			close(sd.notify)
			sd.notify = make(chan struct{})
			sd.mu.Unlock()
			w.Header().Set("X-LT-Seq", strconv.FormatInt(seq, 10))
			_ = json.NewEncoder(w).Encode(map[string]any{"seq": seq})
			return
		}
		after, _ := strconv.ParseInt(r.URL.Query().Get("after"), 10, 64)
		timer := time.NewTimer(80 * time.Millisecond)
		defer timer.Stop()
		for {
			sd.mu.Lock()
			var seq int64
			var b []byte
			if parts[1] == "offer" {
				seq, b = sd.offerSeq, sd.offer
			} else {
				seq, b = sd.answerSeq, sd.answer
			}
			ch := sd.notify
			sd.mu.Unlock()
			if seq != after && len(b) > 0 {
				w.Header().Set("X-LT-Seq", strconv.FormatInt(seq, 10))
				_, _ = w.Write(b)
				return
			}
			select {
			case <-ch:
			case <-r.Context().Done():
				return
			case <-timer.C:
				w.WriteHeader(http.StatusRequestTimeout)
				return
			}
		}
	}))
	defer srv.Close()

	hostMgr := NewManager()
	hostConnected := make(chan string, 4)
	hostPeerLeft := make(chan string, 4)
	hostMgr.SetEventCallback(func(ev map[string]any) {
		switch ev["type"] {
		case "room.connected":
			hostConnected <- ev["remotePeer"].(string)
		case "peer.left":
			hostPeerLeft <- ev["remotePeer"].(string)
		}
	})
	createReq, _ := json.Marshal(map[string]any{"cacheDir": t.TempDir(), "signalUrl": srv.URL})
	createResAny, err := hostMgr.Call("create_room", createReq)
	if err != nil {
		t.Fatal(err)
	}
	joinURL := createResAny.(map[string]any)["joinUrl"].(string)
	defer hostMgr.Call("leave_room", nil)

	// Let host hit multiple 80ms 408 long-poll timeouts before Guest 1 joins.
	time.Sleep(300 * time.Millisecond)

	guest1 := NewManager()
	g1Conn := make(chan struct{}, 1)
	guest1.SetEventCallback(func(ev map[string]any) {
		if ev["type"] == "room.connected" {
			select {
			case g1Conn <- struct{}{}:
			default:
			}
		}
	})
	j1, _ := json.Marshal(map[string]any{"cacheDir": t.TempDir(), "joinUrl": joinURL})
	if _, err := guest1.Call("join_room", j1); err != nil {
		t.Fatal(err)
	}
	var peer1 string
	select {
	case peer1 = <-hostConnected:
	case <-time.After(8 * time.Second):
		t.Fatal("host did not connect with late-joining guest1")
	}
	select {
	case <-g1Conn:
	case <-time.After(5 * time.Second):
		t.Fatal("guest1 did not connect")
	}

	// Guest 1 cleanly leaves -> host receives peer.left and releases seat -> Guest 2 joins same room!
	_, _ = guest1.Call("leave_room", nil)
	select {
	case leftPeer := <-hostPeerLeft:
		if leftPeer != peer1 {
			t.Fatalf("expected peer.left for %s, got %s", peer1, leftPeer)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("host did not receive peer.left after guest1 left")
	}

	guest2 := NewManager()
	defer guest2.Call("leave_room", nil)
	j2, _ := json.Marshal(map[string]any{"cacheDir": t.TempDir(), "joinUrl": joinURL})
	if _, err := guest2.Call("join_room", j2); err != nil {
		t.Fatal(err)
	}
	select {
	case peer2 := <-hostConnected:
		if peer2 == peer1 {
			t.Fatalf("expected distinct guest2 peerId after guest1 left, got %s", peer2)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("host did not admit guest2 after guest1 left cleanly")
	}
}
