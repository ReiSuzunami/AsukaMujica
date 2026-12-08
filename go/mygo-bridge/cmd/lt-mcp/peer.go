package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"strings"
	"sync"
	"time"

	"github.com/AsukaMujica/mygo-bridge/pkg/lt"
	"github.com/AsukaMujica/mygo-bridge/pkg/music"
)

const (
	maxAudioPullBytes  = 100 << 20 // 100 MiB
	maxLyricsPullBytes = 256 << 10 // 256 KiB
	controlAckTimeout  = 3 * time.Second
)

// GuestPeer is the headless Phase 2 guest peer backing cmd/lt-mcp.
// Audio blobs are strictly pull-on-demand when Listen() is called; old blobs are cancelled & deleted on switch/leave.
type GuestPeer struct {
	mgr      *lt.Manager
	cacheDir string

	mu                sync.Mutex
	roomID            string
	connected         bool
	hasSnapshot       bool
	rttMs             int64
	snap              wireSnapshot
	lyricsItemID      string
	lyricsBlobID      string
	lyricsPath        string
	lyrics            *music.Lyrics
	activeAudioPull   *pullWaiter
	currentAudioBlob  string
	currentAudioPath  string
	pendingControlAck map[string]chan controlAck
}

func NewGuestPeer(cacheDir string) (*GuestPeer, error) {
	if cacheDir == "" {
		dir, err := os.MkdirTemp("", "lt-mcp-*")
		if err != nil {
			return nil, err
		}
		cacheDir = dir
	}
	p := &GuestPeer{
		mgr:               lt.NewManager(),
		cacheDir:          cacheDir,
		pendingControlAck: make(map[string]chan controlAck),
	}
	p.mgr.SetEventCallback(p.onEvent)
	return p, nil
}

func (p *GuestPeer) Join(joinURL, signalURL string) (string, error) {
	req, _ := json.Marshal(map[string]any{
		"cacheDir":  p.cacheDir,
		"joinUrl":   strings.TrimSpace(joinURL),
		"signalUrl": strings.TrimSpace(signalURL),
	})
	resAny, err := p.mgr.Call("join_room", req)
	if err != nil {
		return "", err
	}
	res := resAny.(map[string]any)
	roomID := res["roomId"].(string)
	p.mu.Lock()
	p.roomID = roomID
	p.connected = false
	p.hasSnapshot = false
	p.snap = wireSnapshot{}
	p.lyrics = nil
	p.lyricsBlobID = ""
	p.lyricsItemID = ""
	p.lyricsPath = ""
	p.currentAudioBlob = ""
	p.currentAudioPath = ""
	p.failPendingAcksLocked("reset")
	p.mu.Unlock()
	return roomID, nil
}

func (p *GuestPeer) failPendingAcksLocked(code string) {
	for id, ch := range p.pendingControlAck {
		select {
		case ch <- controlAck{ok: false, code: code}:
		default:
		}
		delete(p.pendingControlAck, id)
	}
}

func (p *GuestPeer) Leave() {
	p.mu.Lock()
	rid := p.roomID
	p.roomID = ""
	p.connected = false
	p.hasSnapshot = false
	w := p.activeAudioPull
	p.activeAudioPull = nil
	oldAudioPath, oldLyricsPath := p.currentAudioPath, p.lyricsPath
	p.currentAudioBlob, p.currentAudioPath = "", ""
	p.lyricsBlobID, p.lyricsPath, p.lyricsItemID, p.lyrics = "", "", "", nil
	p.failPendingAcksLocked("left")
	p.mu.Unlock()
	if w != nil {
		select {
		case w.done <- pullOutcome{superseded: true, errCode: "left"}:
		default:
		}
	}
	if oldAudioPath != "" {
		_ = os.Remove(oldAudioPath)
	}
	if oldLyricsPath != "" {
		_ = os.Remove(oldLyricsPath)
	}
	if rid != "" {
		req, _ := json.Marshal(map[string]any{"roomId": rid})
		_, _ = p.mgr.Call("leave_room", req)
	}
}

func (p *GuestPeer) Close() {
	p.Leave()
	_ = os.RemoveAll(p.cacheDir)
}

func (p *GuestPeer) onEvent(ev map[string]any) {
	typ, _ := ev["type"].(string)
	rid, _ := ev["roomId"].(string)
	p.mu.Lock()
	if p.roomID == "" || rid != p.roomID {
		p.mu.Unlock()
		return
	}
	switch typ {
	case "room.connected":
		p.connected = true
	case "room.disconnected":
		p.connected = false
		p.failPendingAcksLocked("disconnected")
	case "peer.left":
		p.mu.Unlock()
		p.Leave()
		return
	case "clock.sync":
		if rtt, ok := ev["rttMs"].(int64); ok {
			p.rttMs = rtt
		}
	case "wire.msg":
		mt, _ := ev["msgType"].(string)
		reqID, _ := ev["reqId"].(string)
		raw, _ := ev["payload"].(string)
		switch mt {
		case "snapshot":
			p.applySnapshotLocked(raw)
		case "ack":
			if ch, ok := p.pendingControlAck[reqID]; ok {
				delete(p.pendingControlAck, reqID)
				select {
				case ch <- controlAck{ok: true}:
				default:
				}
			}
		case "nack":
			if ch, ok := p.pendingControlAck[reqID]; ok {
				delete(p.pendingControlAck, reqID)
				var np struct {
					Code string `json:"code"`
				}
				_ = json.Unmarshal([]byte(raw), &np)
				if np.Code == "" {
					np.Code = "rejected"
				}
				select {
				case ch <- controlAck{ok: false, code: np.Code}:
				default:
				}
			}
		}
	case "blob.progress":
		p.onBlobProgressLocked(ev)
	}
	p.mu.Unlock()
}

func (p *GuestPeer) applySnapshotLocked(raw string) {
	var next wireSnapshot
	if err := json.Unmarshal([]byte(raw), &next); err != nil {
		return
	}
	if p.hasSnapshot && next.Rev < p.snap.Rev {
		return
	}
	// Preserve previous queue ONLY when omitted (nil pointer), not when explicitly cleared ([]).
	if next.Items == nil && p.snap.Items != nil {
		next.Items = p.snap.Items
	}
	if next.PlayOrder == nil && p.snap.PlayOrder != nil {
		next.PlayOrder = p.snap.PlayOrder
	}
	p.snap = next
	p.hasSnapshot = true

	curBlobID := ""
	if next.Blob != nil {
		curBlobID = next.Blob.BlobID
	}
	rid := p.roomID
	if p.currentAudioBlob != "" && p.currentAudioBlob != curBlobID {
		oldBlob, oldPath := p.currentAudioBlob, p.currentAudioPath
		p.currentAudioBlob, p.currentAudioPath = "", ""
		go func() {
			cancelReq, _ := json.Marshal(map[string]any{"roomId": rid, "blobId": oldBlob})
			_, _ = p.mgr.Call("blob_cancel_pull", cancelReq)
			if oldPath != "" {
				_ = os.Remove(oldPath)
			}
		}()
	}
	if p.activeAudioPull != nil && p.activeAudioPull.blobID != curBlobID {
		w := p.activeAudioPull
		p.activeAudioPull = nil
		var sz int64
		if st, err := os.Stat(w.path); err == nil {
			sz = st.Size()
		}
		select {
		case w.done <- pullOutcome{path: w.path, bytes: sz, superseded: true}:
		default:
		}
	}
	if next.CurrentItemID != p.lyricsItemID {
		oldLyrBlob, oldLyrPath := p.lyricsBlobID, p.lyricsPath
		p.lyricsItemID = next.CurrentItemID
		p.lyricsBlobID = ""
		p.lyricsPath = ""
		p.lyrics = nil
		if oldLyrBlob != "" || oldLyrPath != "" {
			go func() {
				if oldLyrBlob != "" {
					cancelReq, _ := json.Marshal(map[string]any{"roomId": rid, "blobId": oldLyrBlob})
					_, _ = p.mgr.Call("blob_cancel_pull", cancelReq)
				}
				if oldLyrPath != "" {
					_ = os.Remove(oldLyrPath)
				}
			}()
		}
	}
	// Automatically pull lightweight lyrics blob (<= 256 KiB); audio is strictly on-demand via Listen().
	if next.Blob != nil && next.Blob.LyricsBlobID != "" && next.Blob.LyricsBlobID != p.lyricsBlobID {
		lid := next.Blob.LyricsBlobID
		p.lyricsBlobID = lid
		go func() {
			req, _ := json.Marshal(map[string]any{
				"roomId": rid, "blobId": lid, "expectedLength": -1, "maxBytes": maxLyricsPullBytes,
			})
			_, _ = p.mgr.Call("blob_pull", req)
		}()
	}
}

func (p *GuestPeer) onBlobProgressLocked(ev map[string]any) {
	bid, _ := ev["blobId"].(string)
	state, _ := ev["state"].(string)
	path, _ := ev["path"].(string)
	written, _ := ev["writtenBytes"].(int64)
	errCode, _ := ev["errorCode"].(string)

	if bid != "" && bid == p.lyricsBlobID {
		if state == "done" && path != "" {
			p.lyricsPath = path
			if raw, err := os.ReadFile(path); err == nil && len(raw) <= maxLyricsPullBytes {
				p.lyrics = decodeLyrics(raw)
			}
		} else if state == "aborted" {
			p.lyricsBlobID = ""
		}
		return
	}
	if p.activeAudioPull != nil && bid == p.activeAudioPull.blobID {
		if state == "done" || state == "aborted" {
			w := p.activeAudioPull
			p.activeAudioPull = nil
			select {
			case w.done <- pullOutcome{
				path: path, bytes: written, complete: state == "done",
				superseded: errCode == "gone", errCode: errCode,
			}:
			default:
			}
		}
	}
}

func (p *GuestPeer) expectedPositionMsLocked() int64 {
	if p.snap.Phase != "playing" || p.snap.Paused {
		return p.snap.PositionMs
	}
	req, _ := json.Marshal(map[string]any{"roomId": p.roomID})
	resAny, err := p.mgr.Call("room_now_ms", req)
	if err != nil {
		return p.snap.PositionMs
	}
	res := resAny.(map[string]any)
	if cal, _ := res["calibrated"].(bool); !cal {
		return p.snap.PositionMs
	}
	nowMs, _ := res["roomNowMs"].(int64)
	elapsed := nowMs - p.snap.PositionAtMonoMs
	if elapsed < 0 {
		elapsed = 0
	}
	pos := p.snap.PositionMs + elapsed
	if cur := p.snap.currentItem(); cur != nil && cur.DurationMs > 0 && pos > cur.DurationMs {
		pos = cur.DurationMs
	}
	return pos
}

func (p *GuestPeer) NowPlaying() map[string]any {
	p.mu.Lock()
	defer p.mu.Unlock()
	pos := p.expectedPositionMsLocked()
	var activeLine string
	if p.lyrics != nil {
		activeLine = activeLyricAt(p.lyrics, pos)
	}
	return map[string]any{
		"connected":       p.connected,
		"phase":           p.snap.Phase,
		"paused":          p.snap.Paused,
		"guestPolicy":     p.snap.GuestPolicy,
		"rttMs":           p.rttMs,
		"elapsedMs":       pos,
		"track":           p.snap.currentItem(),
		"activeLyricLine": activeLine,
		"hasAudioBlob":    p.snap.Blob != nil && p.snap.Blob.BlobID != "",
	}
}

func (p *GuestPeer) GetQueue() map[string]any {
	p.mu.Lock()
	defer p.mu.Unlock()
	return map[string]any{
		"currentItemId": p.snap.CurrentItemID,
		"repeatMode":    p.snap.RepeatMode,
		"shuffle":       p.snap.Shuffle,
		"items":         p.snap.itemsSlice(),
	}
}

func (p *GuestPeer) GetLyrics() map[string]any {
	p.mu.Lock()
	defer p.mu.Unlock()
	pos := p.expectedPositionMsLocked()
	return map[string]any{
		"itemId":     p.snap.CurrentItemID,
		"lyrics":     p.lyrics,
		"activeLine": activeLyricAt(p.lyrics, pos),
	}
}

func (p *GuestPeer) Listen(ctx context.Context) (map[string]any, error) {
	p.mu.Lock()
	if !p.connected || p.roomID == "" {
		p.mu.Unlock()
		return nil, errors.New("not connected to a room")
	}
	if p.snap.Blob == nil || p.snap.Blob.BlobID == "" {
		p.mu.Unlock()
		return nil, errors.New("no active audio blob in room")
	}
	rid, blob := p.roomID, *p.snap.Blob
	// Reuse already-completed file for the exact same active blobId instead of truncating it.
	if p.currentAudioBlob == blob.BlobID && p.currentAudioPath != "" && p.activeAudioPull == nil {
		if st, err := os.Stat(p.currentAudioPath); err == nil && (blob.Length <= 0 || st.Size() == blob.Length) {
			path := p.currentAudioPath
			p.mu.Unlock()
			return map[string]any{"path": path, "mime": blob.Mime, "bytes": st.Size(), "complete": true, "superseded": false}, nil
		}
	}
	waiter := &pullWaiter{blobID: blob.BlobID, done: make(chan pullOutcome, 1)}
	p.activeAudioPull = waiter
	p.currentAudioBlob = blob.BlobID
	p.mu.Unlock()

	req, _ := json.Marshal(map[string]any{
		"roomId": rid, "blobId": blob.BlobID, "expectedLength": blob.Length, "maxBytes": maxAudioPullBytes,
	})
	resAny, err := p.mgr.Call("blob_pull", req)
	if err != nil {
		p.mu.Lock()
		if p.activeAudioPull == waiter {
			p.activeAudioPull = nil
		}
		p.mu.Unlock()
		return nil, err
	}
	destPath := resAny.(map[string]any)["path"].(string)
	p.mu.Lock()
	waiter.path = destPath
	p.currentAudioPath = destPath
	p.mu.Unlock()

	select {
	case out := <-waiter.done:
		return map[string]any{
			"path":       out.path,
			"mime":       blob.Mime,
			"bytes":      out.bytes,
			"complete":   out.complete,
			"superseded": out.superseded,
			"errorCode":  out.errCode,
		}, nil
	case <-ctx.Done():
		p.mu.Lock()
		if p.activeAudioPull == waiter {
			p.activeAudioPull = nil
		}
		p.mu.Unlock()
		cancelReq, _ := json.Marshal(map[string]any{"roomId": rid, "blobId": blob.BlobID})
		_, _ = p.mgr.Call("blob_cancel_pull", cancelReq)
		return nil, ctx.Err()
	}
}

func (p *GuestPeer) Control(ctx context.Context, action string, positionMs int64) (map[string]any, error) {
	p.mu.Lock()
	if !p.connected || p.roomID == "" || !p.hasSnapshot {
		p.mu.Unlock()
		return nil, errors.New("not synced with room host yet")
	}
	if p.snap.GuestPolicy != "full" {
		p.mu.Unlock()
		return nil, errors.New("read_only: host restricted guest controls")
	}
	rid, playRev := p.roomID, p.snap.PlayRev
	reqID := fmt.Sprintf("mcp-%d", time.Now().UnixNano())
	ackCh := make(chan controlAck, 1)
	p.pendingControlAck[reqID] = ackCh
	p.mu.Unlock()

	wireAction := map[string]string{
		"play": "play", "pause": "pause", "next": "skipNext", "prev": "skipPrev", "seek": "seek",
	}[strings.ToLower(strings.TrimSpace(action))]
	if wireAction == "" {
		p.mu.Lock()
		delete(p.pendingControlAck, reqID)
		p.mu.Unlock()
		return nil, fmt.Errorf("unsupported control action %q", action)
	}
	payload := map[string]any{"action": wireAction, "expectedPlayRev": playRev}
	if wireAction == "seek" {
		if positionMs < 0 {
			positionMs = 0
		}
		payload["positionMs"] = positionMs
	}
	req, _ := json.Marshal(map[string]any{
		"roomId": rid, "type": "intent", "reqId": reqID, "payload": payload,
	})
	if _, err := p.mgr.Call("send_control", req); err != nil {
		p.mu.Lock()
		delete(p.pendingControlAck, reqID)
		p.mu.Unlock()
		return nil, err
	}
	timer := time.NewTimer(controlAckTimeout)
	defer timer.Stop()
	select {
	case ack := <-ackCh:
		if !ack.ok {
			return nil, fmt.Errorf("host rejected control (%s)", ack.code)
		}
		return map[string]any{"ok": true, "action": wireAction, "expectedPlayRev": playRev}, nil
	case <-timer.C:
		p.mu.Lock()
		delete(p.pendingControlAck, reqID)
		p.mu.Unlock()
		return nil, errors.New("timeout waiting for host ack")
	case <-ctx.Done():
		p.mu.Lock()
		delete(p.pendingControlAck, reqID)
		p.mu.Unlock()
		return nil, ctx.Err()
	}
}
