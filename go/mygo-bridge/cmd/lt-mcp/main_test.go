package main

import (
	"bufio"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/AsukaMujica/mygo-bridge/pkg/lt"
)

func TestMCPGuestPeerEndToEndStdio(t *testing.T) {
	// Minimal versioned signaling server.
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
		timer := time.NewTimer(5 * time.Second)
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
				w.WriteHeader(408)
				return
			}
		}
	}))
	defer srv.Close()

	// Start host manager with audio + lyrics blobs.
	hostDir := t.TempDir()
	audioBytes := []byte("mcp-pulled-audio-payload-bytes")
	lyricsJSON := `{"lines":[{"start":0,"text":"MCP Line One"},{"start":5000,"text":"MCP Line Two"}]}`
	audioFile := filepath.Join(hostDir, "b_mcp_audio")
	lyricsFile := filepath.Join(hostDir, "l_mcp_lyrics")
	_ = os.WriteFile(audioFile, audioBytes, 0o600)
	_ = os.WriteFile(lyricsFile, []byte(lyricsJSON), 0o600)

	hostMgr := lt.NewManager()
	gotControl := make(chan map[string]any, 4)
	var hostRoomID, hostPeerID string
	hostMgr.SetEventCallback(func(ev map[string]any) {
		switch ev["type"] {
		case "room.connected":
			for _, b := range []struct {
				id, path, mime string
				n              int
			}{
				{"b_mcp_audio", audioFile, "audio/mpeg", len(audioBytes)},
				{"l_mcp_lyrics", lyricsFile, "application/json", len(lyricsJSON)},
			} {
				reg, _ := json.Marshal(map[string]any{"roomId": hostRoomID, "blobId": b.id, "path": b.path, "mime": b.mime})
				_, _ = hostMgr.Call("blob_register", reg)
				prog, _ := json.Marshal(map[string]any{"roomId": hostRoomID, "blobId": b.id, "writtenBytes": b.n, "state": "done"})
				_, _ = hostMgr.Call("blob_progress", prog)
			}
			snap := map[string]any{
				"rev": 1, "playRev": 1, "phase": "playing", "guestPolicy": "full",
				"currentItemId": "r_1", "paused": true, "positionMs": 1200, "positionAtMonoMs": 0,
				"repeatMode": "off", "shuffle": false, "playOrder": []string{"r_1"},
				"blob":  map[string]any{"blobId": "b_mcp_audio", "length": len(audioBytes), "mime": "audio/mpeg", "lyricsBlobId": "l_mcp_lyrics"},
				"items": []map[string]any{{"itemId": "r_1", "sourcePeer": hostPeerID, "title": "Song A", "artist": "Band", "durationMs": 60000}},
			}
			send, _ := json.Marshal(map[string]any{"roomId": hostRoomID, "type": "snapshot", "payload": snap})
			_, _ = hostMgr.Call("send_control", send)
		case "wire.msg":
			if ev["msgType"] == "intent" {
				reqID, _ := ev["reqId"].(string)
				ack, _ := json.Marshal(map[string]any{
					"roomId": hostRoomID, "type": "ack", "reqId": reqID, "payload": map[string]any{"ok": true},
				})
				_, _ = hostMgr.Call("send_control", ack)
				gotControl <- ev
			}
		}
	})
	createReq, _ := json.Marshal(map[string]any{"cacheDir": hostDir, "signalUrl": srv.URL})
	resAny, err := hostMgr.Call("create_room", createReq)
	if err != nil {
		t.Fatal(err)
	}
	res := resAny.(map[string]any)
	hostRoomID = res["roomId"].(string)
	hostPeerID = res["peerId"].(string)
	joinURL := res["joinUrl"].(string)
	defer hostMgr.Call("leave_room", nil)

	// Wire MCPServer over stdio pipes.
	peer, err := NewGuestPeer(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer peer.Close()
	mcp := NewMCPServer(peer)

	inR, inW := io.Pipe()
	outR, outW := io.Pipe()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go func() { _ = mcp.ServeStdio(ctx, inR, outW) }()

	outScanner := bufio.NewScanner(outR)
	callRPC := func(id int, method string, params any) map[string]any {
		req := map[string]any{"jsonrpc": "2.0", "id": id, "method": method}
		if params != nil {
			req["params"] = params
		}
		raw, _ := json.Marshal(req)
		_, _ = inW.Write(append(raw, '\n'))
		if !outScanner.Scan() {
			t.Fatalf("stdio EOF waiting for response %d", id)
		}
		var resp map[string]any
		if err := json.Unmarshal(outScanner.Bytes(), &resp); err != nil {
			t.Fatalf("bad response JSON: %v", err)
		}
		return resp
	}
	callToolText := func(id int, name string, args any) map[string]any {
		resp := callRPC(id, "tools/call", map[string]any{"name": name, "arguments": args})
		result := resp["result"].(map[string]any)
		if isErr, _ := result["isError"].(bool); isErr {
			t.Fatalf("tool %s returned error: %+v", name, result)
		}
		content := result["content"].([]any)[0].(map[string]any)["text"].(string)
		var out map[string]any
		_ = json.Unmarshal([]byte(content), &out)
		return out
	}

	initResp := callRPC(1, "initialize", map[string]any{})
	if initResp["error"] != nil {
		t.Fatalf("initialize error: %+v", initResp)
	}
	listResp := callRPC(2, "tools/list", nil)
	if len(listResp["result"].(map[string]any)["tools"].([]any)) < 7 {
		t.Fatalf("expected 7 MCP tools, got %+v", listResp)
	}

	_ = callToolText(3, "join_room", map[string]any{"joinUrl": joinURL})

	// Wait for snapshot + automatic lyrics pull (without touching audio!).
	deadline := time.Now().Add(8 * time.Second)
	var np map[string]any
	for time.Now().Before(deadline) {
		np = callToolText(4, "now_playing", map[string]any{})
		if np["activeLyricLine"] == "MCP Line One" {
			break
		}
		time.Sleep(80 * time.Millisecond)
	}
	if np["activeLyricLine"] != "MCP Line One" || np["hasAudioBlob"] != true {
		t.Fatalf("now_playing did not converge: %+v", np)
	}

	// On-demand audio pull via listen tool!
	listened := callToolText(5, "listen", map[string]any{})
	if listened["complete"] != true {
		t.Fatalf("listen did not complete: %+v", listened)
	}
	pulledBytes, err := os.ReadFile(listened["path"].(string))
	if err != nil || string(pulledBytes) != string(audioBytes) {
		t.Fatalf("pulled audio mismatch: err=%v got=%q", err, string(pulledBytes))
	}

	// Control tool sends intent with expectedPlayRev.
	_ = callToolText(6, "control", map[string]any{"action": "pause"})
	select {
	case ev := <-gotControl:
		if !strings.Contains(ev["payload"].(string), `"action":"pause"`) {
			t.Fatalf("unexpected control payload: %+v", ev)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("host did not receive control intent from lt-mcp")
	}

	_ = callToolText(7, "leave_room", map[string]any{})
	_ = inW.Close()
}
