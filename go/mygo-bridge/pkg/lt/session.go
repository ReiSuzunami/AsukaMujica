package lt

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/quic-go/quic-go"
)

// RoomConfig configures a Phase 1 ephemeral 1v1 room session.
type RoomConfig struct {
	CacheDir           string
	SignalURL          string
	TurnURL            string
	TurnUser           string
	TurnPass           string
	RoomSecret         []byte
	RoomSlotOverride   string
	IdentitySeed       []byte
	ExpectedHostPeerID string
	IsHost             bool
	RelayOnly          bool
}

type pullEntry struct {
	token  uint64
	cancel context.CancelFunc
	done   chan struct{}
}

// RoomSession owns the full non-blocking lifecycle of one active Listen Together room:
// ICE signaling + PQC mTLS QUIC + ordered control stream + clock sync + BlobRegistry + pulls.
type RoomSession struct {
	RoomID     string
	IsHost     bool
	Identity   *Identity
	RoomSecret []byte
	RoomSlot   string
	JoinURL    string
	CacheDir   string

	cfg     RoomConfig
	clock   *ClockSync
	blobs   *BlobRegistry
	emit    EventCallback
	ctx     context.Context
	cancel  context.CancelFunc
	httpCli *http.Client

	mu            sync.Mutex
	sess          *PeerSession
	ctrl          *ControlChannel
	admittedGuest string
	invitedGuests map[string]bool
	connected     bool
	pulls         map[string]*pullEntry
	nextPullTok   uint64
	lastOfferSeq  int64
	lastAnswerSeq int64
	offerNonce    int64
	closed        bool
}

func startRoomSession(cfg RoomConfig, clock *MonotonicClock, emit EventCallback) (*RoomSession, error) {
	if cfg.CacheDir == "" {
		return nil, errors.New("cacheDir is required")
	}
	if !cfg.IsHost && cfg.ExpectedHostPeerID == "" {
		return nil, errors.New("expectedHostPeerId is required for guest join")
	}
	id, err := GenerateIdentityFromSeed(AlgMLDSA44, cfg.IdentitySeed)
	if err != nil {
		return nil, err
	}
	secret := cfg.RoomSecret
	slot := strings.TrimSpace(cfg.RoomSlotOverride)
	if cfg.IsHost && len(secret) == 0 {
		secret = make([]byte, 16)
		if _, err := rand.Read(secret); err != nil {
			return nil, err
		}
	}
	if slot == "" {
		if len(secret) == 0 {
			return nil, errors.New("roomSecret or roomSlot is required")
		}
		slot = RoomSlot(secret)
	}
	roomIDBytes := make([]byte, 8)
	_, _ = rand.Read(roomIDBytes)
	roomID := "rm_" + base64.RawURLEncoding.EncodeToString(roomIDBytes)

	ltRoot := filepath.Join(cfg.CacheDir, "lt")
	roomDir := filepath.Join(ltRoot, roomID)
	if err := os.MkdirAll(roomDir, 0o700); err != nil {
		return nil, fmt.Errorf("create room cache dir: %w", err)
	}
	// Sweep stale crash leftovers (rm_*) asynchronously before/after starting the new room.
	go sweepStaleRoomDirs(ltRoot, roomID)

	ctx, cancel := context.WithCancel(context.Background())
	joinURL := ""
	if cfg.IsHost {
		joinURL = FormatJoinURL(secret, id.PeerID, cfg.SignalURL)
	}

	rs := &RoomSession{
		RoomID:        roomID,
		IsHost:        cfg.IsHost,
		Identity:      id,
		RoomSecret:    secret,
		RoomSlot:      slot,
		JoinURL:       joinURL,
		CacheDir:      roomDir,
		cfg:           cfg,
		clock:         NewClockSync(clock, cfg.IsHost),
		blobs:         NewBlobRegistry(),
		emit:          emit,
		ctx:           ctx,
		cancel:        cancel,
		httpCli:       &http.Client{Timeout: 20 * time.Second},
		invitedGuests: make(map[string]bool),
		pulls:         make(map[string]*pullEntry),
	}

	go rs.runLoop()
	return rs, nil
}

func (r *RoomSession) emitEvent(typ string, fields map[string]any) {
	if r.emit == nil {
		return
	}
	ev := make(map[string]any, len(fields)+2)
	for k, v := range fields {
		ev[k] = v
	}
	ev["roomId"] = r.RoomID
	ev["type"] = typ
	r.emit(ev)
}

func sweepStaleRoomDirs(ltRoot, keepRoomID string) {
	entries, err := os.ReadDir(ltRoot)
	if err != nil {
		return
	}
	for _, e := range entries {
		if e.IsDir() && strings.HasPrefix(e.Name(), "rm_") && e.Name() != keepRoomID {
			_ = os.RemoveAll(filepath.Join(ltRoot, e.Name()))
		}
	}
}

func (r *RoomSession) Close() {
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		return
	}
	r.closed = true
	ctrl, sess := r.ctrl, r.sess
	pulls := make([]*pullEntry, 0, len(r.pulls))
	for id, pe := range r.pulls {
		pulls = append(pulls, pe)
		delete(r.pulls, id)
	}
	r.ctrl, r.sess, r.connected = nil, nil, false
	r.mu.Unlock()

	for _, pe := range pulls {
		pe.cancel()
	}
	r.blobs.RevokeAll()
	r.emitEvent("room.closed", nil)
	// Never block the caller (Android main-thread JNI) on network leave/ICE teardown/disk removal.
	// Flush "leave" BEFORE cancelling r.ctx/sess so the peer receives it and releases the guest seat.
	go func() {
		if ctrl != nil {
			ctrl.SendAndCloseBestEffort(WireMsg{Type: "leave"}, 250*time.Millisecond)
		}
		r.cancel()
		if sess != nil {
			_ = sess.Close()
		}
		for _, pe := range pulls {
			<-pe.done
		}
		_ = os.RemoveAll(r.CacheDir)
	}()
}

func (r *RoomSession) SendControl(msg WireMsg) error {
	r.mu.Lock()
	ctrl := r.ctrl
	r.mu.Unlock()
	if ctrl == nil {
		return errors.New("peer not connected")
	}
	return ctrl.Send(msg)
}

func (r *RoomSession) InviteGuest(peerID string) {
	r.mu.Lock()
	r.invitedGuests[peerID] = true
	r.mu.Unlock()
}

func (r *RoomSession) invitedGuestsSnapshot() map[string]bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.invitedGuests) == 0 {
		return nil
	}
	cp := make(map[string]bool, len(r.invitedGuests))
	for k, v := range r.invitedGuests {
		cp[k] = v
	}
	return cp
}

func (r *RoomSession) RegisterBlob(blobID, path, mime string) *BlobEntry {
	return r.blobs.Register(blobID, path, mime)
}

func (r *RoomSession) UpdateBlobProgress(blobID string, writtenBytes int64, state BlobState) error {
	e, ok := r.blobs.Get(blobID)
	if !ok {
		return fmt.Errorf("blob %s not registered", blobID)
	}
	switch state {
	case BlobFilling:
		e.UpdateProgress(writtenBytes)
	case BlobDone:
		e.MarkDone(writtenBytes)
	case BlobAborted:
		e.MarkAborted()
	default:
		return fmt.Errorf("unknown blob state %q", state)
	}
	return nil
}

func (r *RoomSession) RevokeBlob(blobID string) {
	r.blobs.Revoke(blobID)
}

func (r *RoomSession) StartPull(blobID string, expectedLength, maxBytes int64) (string, error) {
	if !isValidBlobID(blobID) {
		return "", errors.New("invalid blobId")
	}
	r.mu.Lock()
	sess := r.sess
	if sess == nil || r.closed {
		r.mu.Unlock()
		return "", errors.New("peer not connected")
	}
	prev := r.pulls[blobID]
	r.nextPullTok++
	tok := r.nextPullTok
	pullCtx, pullCancel := context.WithCancel(r.ctx)
	pe := &pullEntry{token: tok, cancel: pullCancel, done: make(chan struct{})}
	r.pulls[blobID] = pe
	r.mu.Unlock()

	if prev != nil {
		prev.cancel()
	}

	destPath := filepath.Join(r.CacheDir, blobID)
	go func() {
		defer close(pe.done)
		defer func() {
			pullCancel()
			r.mu.Lock()
			if cur, ok := r.pulls[blobID]; ok && cur.token == tok {
				delete(r.pulls, blobID)
			}
			r.mu.Unlock()
		}()
		// Wait for any superseded pull on the same blobID to finish before O_TRUNC.
		if prev != nil {
			select {
			case <-prev.done:
			case <-pullCtx.Done():
				return
			}
		}
		isCurrent := func() bool {
			r.mu.Lock()
			cur := r.pulls[blobID]
			r.mu.Unlock()
			return cur != nil && cur.token == tok
		}

		var lastEmit int64
		var lastEmitTime time.Time
		n, err := PullBlob(pullCtx, sess.Conn, blobID, destPath, expectedLength, maxBytes, func(pr PullProgress) {
			// Suppress raw BlobAborted here so the single authoritative error block below emits once with errorCode.
			if pr.State == BlobAborted || !isCurrent() {
				return
			}
			now := time.Now()
			if pr.State != BlobFilling || lastEmit == 0 || pr.WrittenBytes-lastEmit >= 32*1024 || now.Sub(lastEmitTime) >= 80*time.Millisecond {
				lastEmit = pr.WrittenBytes
				lastEmitTime = now
				r.emitEvent("blob.progress", map[string]any{
					"blobId": blobID, "path": destPath, "writtenBytes": pr.WrittenBytes, "state": string(pr.State),
				})
			}
		})
		if err != nil && isCurrent() {
			code := "transport"
			if errors.Is(err, ErrBlobGone) {
				code = "gone"
			} else if errors.Is(err, context.Canceled) {
				code = "cancelled"
			}
			r.emitEvent("blob.progress", map[string]any{
				"blobId": blobID, "path": destPath, "writtenBytes": n,
				"state": string(BlobAborted), "errorCode": code, "error": err.Error(),
			})
		}
	}()
	return destPath, nil
}

func (r *RoomSession) CancelPull(blobID string) {
	r.mu.Lock()
	pe, ok := r.pulls[blobID]
	// Keep pe in r.pulls until its goroutine exits so a subsequent StartPull(blobID) waits on <-pe.done before O_TRUNC.
	r.mu.Unlock()
	if ok {
		pe.cancel()
	}
}

func (r *RoomSession) isClosed() bool { r.mu.Lock(); defer r.mu.Unlock(); return r.closed }

func (r *RoomSession) runLoop() {
	var attempt int64
	backoff := 300 * time.Millisecond
	for r.ctx.Err() == nil && !r.isClosed() {
		attempt++
		r.emitEvent("room.connecting", map[string]any{"attempt": attempt})
		sess, err := r.establishOnce(r.ctx)
		if err != nil {
			if r.ctx.Err() != nil || r.isClosed() {
				return
			}
			r.emitEvent("room.reconnecting", map[string]any{"error": err.Error()})
			select {
			case <-time.After(backoff):
			case <-r.ctx.Done():
				return
			}
			if backoff < 3*time.Second {
				backoff *= 2
			}
			continue
		}
		if r.isClosed() {
			_ = sess.Close()
			return
		}
		backoff = 300 * time.Millisecond
		r.serveConnectedSession(sess)
	}
}

func (r *RoomSession) serveConnectedSession(sess *PeerSession) {
	connCtx, connCancel := context.WithCancel(r.ctx)
	defer connCancel()
	defer sess.Close()

	// Open/accept control stream #1. Host sends immediate ctrl.open to flush QUIC stream creation.
	var (
		ctrlStream *quic.Stream
		err        error
	)
	if r.IsHost {
		ctrlStream, err = sess.Conn.OpenStreamSync(connCtx)
	} else {
		ctrlStream, err = sess.Conn.AcceptStream(connCtx)
	}
	if err != nil {
		return
	}
	ctrl := NewControlChannel(ctrlStream)
	defer ctrl.Close()
	if r.IsHost {
		if serr := ctrl.Send(WireMsg{Type: "ctrl.open"}); serr != nil {
			return
		}
	}

	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		return
	}
	r.sess, r.ctrl, r.connected = sess, ctrl, true
	r.mu.Unlock()

	defer func() {
		r.mu.Lock()
		if r.sess == sess {
			r.sess, r.ctrl, r.connected = nil, nil, false
		}
		r.mu.Unlock()
		r.emitEvent("room.disconnected", map[string]any{"remotePeer": sess.RemotePeer})
	}()

	r.emitEvent("room.connected", map[string]any{
		"remotePeer": sess.RemotePeer, "selectedPair": selectedPairString(sess.Agent),
	})

	go func() {
		for {
			st, aerr := sess.Conn.AcceptStream(connCtx)
			if aerr != nil {
				return
			}
			go func() { _ = r.blobs.ServeBlobStream(connCtx, st, sess.RemotePeer) }()
		}
	}()

	if !r.IsHost {
		go r.runClockPingLoop(connCtx, ctrl)
	}

	_ = ctrl.ReadLoop(connCtx, func(msg WireMsg) {
		switch msg.Type {
		case "ctrl.open":
			return
		case "clock.ping":
			var p clockPingPayload
			if json.Unmarshal(msg.Payload, &p) == nil {
				pongRaw, _ := json.Marshal(clockPongPayload{T1MonoMs: p.T1MonoMs, T2MonoMs: r.clock.RoomNowMs()})
				_ = ctrl.Send(WireMsg{Type: "clock.pong", Payload: pongRaw})
			}
		case "clock.pong":
			var p clockPongPayload
			if json.Unmarshal(msg.Payload, &p) == nil {
				rtt, off := r.clock.RecordPong(p.T1MonoMs, p.T2MonoMs, r.clock.clock.NowMs())
				r.emitEvent("clock.sync", map[string]any{"rttMs": rtt, "offsetMs": off})
			}
		case "leave":
			if r.IsHost {
				// Authenticated mTLS guest left cleanly: release the single guest seat for a new guest.
				r.mu.Lock()
				if r.admittedGuest == sess.RemotePeer {
					r.admittedGuest = ""
				}
				r.mu.Unlock()
			}
			r.emitEvent("peer.left", map[string]any{"remotePeer": sess.RemotePeer})
			connCancel()
		default:
			r.emitEvent("wire.msg", map[string]any{"msgType": msg.Type, "reqId": msg.ReqID, "payload": string(msg.Payload)})
		}
	})
}

func (r *RoomSession) runClockPingLoop(ctx context.Context, ctrl *ControlChannel) {
	sendPing := func() {
		raw, _ := json.Marshal(clockPingPayload{T1MonoMs: r.clock.clock.NowMs()})
		_ = ctrl.Send(WireMsg{Type: "clock.ping", Payload: raw})
	}
	for i := 0; i < 3; i++ {
		sendPing()
		select {
		case <-time.After(150 * time.Millisecond):
		case <-ctx.Done():
			return
		}
	}
	tk := time.NewTicker(ClockPingInterval)
	defer tk.Stop()
	for {
		select {
		case <-tk.C:
			sendPing()
		case <-ctx.Done():
			return
		}
	}
}
