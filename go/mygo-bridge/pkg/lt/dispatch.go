package lt

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"sync"
	"time"
)

const DefaultSignalURL = "https://lt.asukamujica.dev"

func isValidBlobID(id string) bool {
	if len(id) == 0 || len(id) > 40 {
		return false
	}
	for i := 0; i < len(id); i++ {
		c := id[i]
		ok := (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-'
		if !ok {
			return false
		}
	}
	return true
}

// EventCallback forwards asynchronous Listen Together events to the Kotlin host (invokeHost("lt.event", ...)).
type EventCallback func(payload map[string]any)

// Manager is the process-level Listen Together runtime facade invoked via mygo_lt_call.
// All room and blob operations are non-blocking and scoped to a single active RoomSession.
type Manager struct {
	mu      sync.Mutex
	clock   *MonotonicClock
	onEvent EventCallback
	room    *RoomSession
}

func NewManager() *Manager {
	return &Manager{
		clock: NewMonotonicClock(),
	}
}

func (m *Manager) SetEventCallback(cb EventCallback) {
	m.mu.Lock()
	m.onEvent = cb
	m.mu.Unlock()
}

func (m *Manager) emit(payload map[string]any) {
	m.mu.Lock()
	cb := m.onEvent
	m.mu.Unlock()
	if cb != nil {
		cb(payload)
	}
}

func (m *Manager) requireRoom(roomID string) (*RoomSession, error) {
	m.mu.Lock()
	r := m.room
	m.mu.Unlock()
	if r == nil {
		return nil, errors.New("no active listen room")
	}
	if roomID != "" && r.RoomID != roomID {
		return nil, fmt.Errorf("stale roomId %s (active %s)", roomID, r.RoomID)
	}
	return r, nil
}

// Call dispatches non-blocking JSON control calls from mygo_lt_call.
func (m *Manager) Call(method string, paramsJSON []byte) (any, error) {
	switch method {
	case "create_room":
		var p struct {
			CacheDir        string `json:"cacheDir"`
			SignalURL       string `json:"signalUrl"`
			TurnURL         string `json:"turnUrl"`
			TurnUser        string `json:"turnUser"`
			TurnPass        string `json:"turnPass"`
			IdentitySeedB64 string `json:"identitySeedB64"`
			RelayOnly       bool   `json:"relayOnly"`
		}
		if err := json.Unmarshal(paramsJSON, &p); err != nil {
			return nil, err
		}
		seed, err := decodeOptionalSeed(p.IdentitySeedB64)
		if err != nil {
			return nil, err
		}
		return m.replaceRoom(RoomConfig{
			CacheDir:     p.CacheDir,
			SignalURL:    p.SignalURL,
			TurnURL:      p.TurnURL,
			TurnUser:     p.TurnUser,
			TurnPass:     p.TurnPass,
			IdentitySeed: seed,
			IsHost:       true,
			RelayOnly:    p.RelayOnly,
		})

	case "join_room":
		var p struct {
			CacheDir        string `json:"cacheDir"`
			JoinURL         string `json:"joinUrl"`
			SignalURL       string `json:"signalUrl"`
			TurnURL         string `json:"turnUrl"`
			TurnUser        string `json:"turnUser"`
			TurnPass        string `json:"turnPass"`
			IdentitySeedB64 string `json:"identitySeedB64"`
			RelayOnly       bool   `json:"relayOnly"`
		}
		if err := json.Unmarshal(paramsJSON, &p); err != nil {
			return nil, err
		}
		seed, err := decodeOptionalSeed(p.IdentitySeedB64)
		if err != nil {
			return nil, err
		}
		secret, hostPeerID, urlServer, err := ParseJoinURL(p.JoinURL)
		if err != nil {
			return nil, err
		}
		sigURL := strings.TrimSpace(p.SignalURL)
		if urlServer != "" {
			sigURL = urlServer
		}
		if sigURL == "" {
			sigURL = DefaultSignalURL
		}
		return m.replaceRoom(RoomConfig{
			CacheDir:           p.CacheDir,
			SignalURL:          sigURL,
			TurnURL:            p.TurnURL,
			TurnUser:           p.TurnUser,
			TurnPass:           p.TurnPass,
			RoomSecret:         secret,
			IdentitySeed:       seed,
			ExpectedHostPeerID: hostPeerID,
			IsHost:             false,
			RelayOnly:          p.RelayOnly,
		})

	case "join_friend_room":
		var p struct {
			CacheDir        string `json:"cacheDir"`
			RoomSlot        string `json:"roomSlot"`
			HostPeerID      string `json:"hostPeerId"`
			SignalURL       string `json:"signalUrl"`
			IdentitySeedB64 string `json:"identitySeedB64"`
			RelayOnly       bool   `json:"relayOnly"`
		}
		if err := json.Unmarshal(paramsJSON, &p); err != nil {
			return nil, err
		}
		seed, err := decodeOptionalSeed(p.IdentitySeedB64)
		if err != nil || len(seed) != 32 {
			return nil, errors.New("valid 32-byte identitySeedB64 required for friend join")
		}
		if len(strings.TrimSpace(p.RoomSlot)) != 43 || len(strings.TrimSpace(p.HostPeerID)) != 43 {
			return nil, errors.New("invalid roomSlot or hostPeerId")
		}
		sigURL := strings.TrimSpace(p.SignalURL)
		if sigURL == "" {
			sigURL = DefaultSignalURL
		}
		return m.replaceRoom(RoomConfig{
			CacheDir:           p.CacheDir,
			SignalURL:          sigURL,
			RoomSlotOverride:   strings.TrimSpace(p.RoomSlot),
			IdentitySeed:       seed,
			ExpectedHostPeerID: strings.TrimSpace(p.HostPeerID),
			IsHost:             false,
			RelayOnly:          p.RelayOnly,
		})

	case "get_identity":
		var p struct {
			IdentitySeedB64 string `json:"identitySeedB64"`
		}
		if err := json.Unmarshal(paramsJSON, &p); err != nil {
			return nil, err
		}
		seed, err := decodeOptionalSeed(p.IdentitySeedB64)
		if err != nil || len(seed) != 32 {
			return nil, errors.New("valid 32-byte identitySeedB64 required")
		}
		id, err := GenerateIdentityFromSeed(AlgMLDSA44, seed)
		if err != nil {
			return nil, err
		}
		return map[string]any{"peerId": id.PeerID, "alg": id.Alg}, nil

	case "send_friend_invite":
		var p struct {
			RoomID          string `json:"roomId"`
			ToPeerID        string `json:"toPeerId"`
			SignalURL       string `json:"signalUrl"`
			IdentitySeedB64 string `json:"identitySeedB64"`
		}
		if err := json.Unmarshal(paramsJSON, &p); err != nil {
			return nil, err
		}
		r, err := m.requireRoom(p.RoomID)
		if err != nil {
			return nil, err
		}
		if !r.IsHost || r.RoomSlot == "" {
			return nil, errors.New("only host with active room can send friend invite")
		}
		seed, err := decodeOptionalSeed(p.IdentitySeedB64)
		if err != nil || len(seed) != 32 {
			return nil, errors.New("valid 32-byte identitySeedB64 required to sign friend invite")
		}
		senderID, err := GenerateIdentityFromSeed(AlgMLDSA44, seed)
		if err != nil {
			return nil, err
		}
		toPeer := strings.TrimSpace(p.ToPeerID)
		sigURL := strings.TrimSpace(p.SignalURL)
		if sigURL == "" {
			sigURL = r.cfg.SignalURL
		}
		r.InviteGuest(toPeer)
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		if err := SendFriendInvite(ctx, r.httpCli, sigURL, senderID, toPeer, r.RoomSlot, r.Identity.PeerID); err != nil {
			return nil, err
		}
		return map[string]any{"sent": true}, nil

	case "poll_friend_invites":
		var p struct {
			MyPeerID  string   `json:"myPeerId"`
			SignalURL string   `json:"signalUrl"`
			AfterSeq  int64    `json:"afterSeq"`
			FriendIDs []string `json:"friendIds"`
		}
		if err := json.Unmarshal(paramsJSON, &p); err != nil {
			return nil, err
		}
		allowed := make(map[string]bool, len(p.FriendIDs))
		for _, fid := range p.FriendIDs {
			allowed[fid] = true
		}
		ctx, cancel := context.WithTimeout(context.Background(), 18*time.Second)
		defer cancel()
		invs, seq, timedOut, err := PollFriendInvites(ctx, nil, p.SignalURL, p.MyPeerID, p.AfterSeq, allowed)
		if err != nil {
			return nil, err
		}
		return map[string]any{"seq": seq, "timedOut": timedOut, "invites": invs}, nil

	case "leave_room":
		var p struct {
			RoomID string `json:"roomId"`
		}
		if len(paramsJSON) > 0 {
			_ = json.Unmarshal(paramsJSON, &p)
		}
		m.mu.Lock()
		old := m.room
		if old != nil && (p.RoomID == "" || old.RoomID == p.RoomID) {
			m.room = nil
		} else {
			old = nil
		}
		m.mu.Unlock()
		if old != nil {
			old.Close()
		}
		return map[string]any{"left": old != nil}, nil

	case "send_control":
		var p struct {
			RoomID  string          `json:"roomId"`
			Type    string          `json:"type"`
			ReqID   string          `json:"reqId"`
			Payload json.RawMessage `json:"payload"`
		}
		if err := json.Unmarshal(paramsJSON, &p); err != nil {
			return nil, err
		}
		r, err := m.requireRoom(p.RoomID)
		if err != nil {
			return nil, err
		}
		if err := r.SendControl(WireMsg{Type: p.Type, ReqID: p.ReqID, Payload: p.Payload}); err != nil {
			return nil, err
		}
		return map[string]any{"sent": true}, nil

	case "blob_register":
		var p struct {
			RoomID string `json:"roomId"`
			BlobID string `json:"blobId"`
			Path   string `json:"path"`
			Mime   string `json:"mime"`
		}
		if err := json.Unmarshal(paramsJSON, &p); err != nil {
			return nil, err
		}
		r, err := m.requireRoom(p.RoomID)
		if err != nil {
			return nil, err
		}
		if !isValidBlobID(p.BlobID) {
			return nil, errors.New("invalid blobId")
		}
		r.RegisterBlob(p.BlobID, p.Path, p.Mime)
		return map[string]any{"registered": true}, nil

	case "blob_progress":
		var p struct {
			RoomID       string `json:"roomId"`
			BlobID       string `json:"blobId"`
			WrittenBytes int64  `json:"writtenBytes"`
			State        string `json:"state"`
		}
		if err := json.Unmarshal(paramsJSON, &p); err != nil {
			return nil, err
		}
		r, err := m.requireRoom(p.RoomID)
		if err != nil {
			return nil, err
		}
		if err := r.UpdateBlobProgress(p.BlobID, p.WrittenBytes, BlobState(p.State)); err != nil {
			return nil, err
		}
		return map[string]any{"ok": true}, nil

	case "blob_revoke":
		var p struct {
			RoomID string `json:"roomId"`
			BlobID string `json:"blobId"`
		}
		if err := json.Unmarshal(paramsJSON, &p); err != nil {
			return nil, err
		}
		r, err := m.requireRoom(p.RoomID)
		if err != nil {
			return nil, err
		}
		r.RevokeBlob(p.BlobID)
		return map[string]any{"revoked": true}, nil

	case "blob_pull":
		var p struct {
			RoomID         string `json:"roomId"`
			BlobID         string `json:"blobId"`
			ExpectedLength int64  `json:"expectedLength"`
			MaxBytes       int64  `json:"maxBytes"`
		}
		if err := json.Unmarshal(paramsJSON, &p); err != nil {
			return nil, err
		}
		r, err := m.requireRoom(p.RoomID)
		if err != nil {
			return nil, err
		}
		destPath, err := r.StartPull(p.BlobID, p.ExpectedLength, p.MaxBytes)
		if err != nil {
			return nil, err
		}
		return map[string]any{"path": destPath}, nil

	case "blob_cancel_pull":
		var p struct {
			RoomID string `json:"roomId"`
			BlobID string `json:"blobId"`
		}
		if err := json.Unmarshal(paramsJSON, &p); err != nil {
			return nil, err
		}
		r, err := m.requireRoom(p.RoomID)
		if err != nil {
			return nil, err
		}
		r.CancelPull(p.BlobID)
		return map[string]any{"cancelled": true}, nil

	case "room_now_ms":
		var p struct {
			RoomID string `json:"roomId"`
		}
		if len(paramsJSON) > 0 {
			_ = json.Unmarshal(paramsJSON, &p)
		}
		r, err := m.requireRoom(p.RoomID)
		if err != nil {
			return nil, err
		}
		rtt, off, calibrated := r.clock.Stats()
		return map[string]any{
			"roomNowMs":  r.clock.RoomNowMs(),
			"rttMs":      rtt,
			"offsetMs":   off,
			"calibrated": calibrated,
		}, nil

	case "status":
		m.mu.Lock()
		r := m.room
		m.mu.Unlock()
		if r == nil {
			return map[string]any{"active": false}, nil
		}
		r.mu.Lock()
		conn := r.connected
		guest := r.admittedGuest
		r.mu.Unlock()
		return map[string]any{
			"active":        true,
			"roomId":        r.RoomID,
			"isHost":        r.IsHost,
			"peerId":        r.Identity.PeerID,
			"joinUrl":       r.JoinURL,
			"connected":     conn,
			"admittedGuest": guest,
			"roomNowMs":     r.clock.RoomNowMs(),
		}, nil

	default:
		return nil, fmt.Errorf("unknown lt method %q", method)
	}
}

func decodeOptionalSeed(b64 string) ([]byte, error) {
	b64 = strings.TrimSpace(b64)
	if b64 == "" {
		return nil, nil
	}
	raw, err := base64.RawURLEncoding.DecodeString(b64)
	if err != nil {
		raw, err = base64.StdEncoding.DecodeString(b64)
	}
	if err != nil || len(raw) != 32 {
		return nil, errors.New("invalid identitySeedB64")
	}
	return raw, nil
}

func (m *Manager) replaceRoom(cfg RoomConfig) (any, error) {
	m.mu.Lock()
	prev := m.room
	m.room = nil
	m.mu.Unlock()
	if prev != nil {
		prev.Close()
	}

	rs, err := startRoomSession(cfg, m.clock, m.emit)
	if err != nil {
		return nil, err
	}
	m.mu.Lock()
	m.room = rs
	m.mu.Unlock()
	return map[string]any{
		"roomId":     rs.RoomID,
		"isHost":     rs.IsHost,
		"peerId":     rs.Identity.PeerID,
		"roomSlot":   rs.RoomSlot,
		"joinUrl":    rs.JoinURL,
		"hostPeerId": cfg.ExpectedHostPeerID,
		"cacheDir":   rs.CacheDir,
	}, nil
}
