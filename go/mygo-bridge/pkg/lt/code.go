package lt

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// Unambiguous 32-char alphabet (excludes 0/O, 1/I) for human-friendly 6-char Jam room codes.
const roomCodeAlphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
const roomCodeLen = 6

// GenerateRoomCode creates a cryptographically random 6-character Jam room code (raw, no hyphen).
func GenerateRoomCode() (string, error) {
	buf := make([]byte, roomCodeLen)
	if _, err := rand.Read(buf); err != nil {
		return "", err
	}
	out := make([]byte, roomCodeLen)
	for i, b := range buf {
		out[i] = roomCodeAlphabet[int(b)%len(roomCodeAlphabet)]
	}
	return string(out), nil
}

// FormatRoomCode formats a 6-character code as "XXX-XXX".
func FormatRoomCode(raw string) string {
	norm, ok := NormalizeRoomCode(raw)
	if !ok {
		return ""
	}
	return norm[:3] + "-" + norm[3:]
}

// NormalizeRoomCode parses a user-entered 6-character room code (case-insensitive, ignoring spaces/hyphens).
func NormalizeRoomCode(raw string) (string, bool) {
	s := strings.TrimSpace(raw)
	if strings.Contains(s, "://") || len(s) > 16 {
		return "", false
	}
	var b strings.Builder
	for i := 0; i < len(s); i++ {
		c := s[i]
		if c == '-' || c == ' ' || c == '\t' {
			continue
		}
		if c >= 'a' && c <= 'z' {
			c -= 'a' - 'A'
		}
		if !strings.ContainsRune(roomCodeAlphabet, rune(c)) {
			return "", false
		}
		b.WriteByte(c)
	}
	if b.Len() != roomCodeLen {
		return "", false
	}
	return b.String(), true
}

// CodeSlotAndKey derives the server lookup slot and AES-256-GCM sealing key from a normalized room code.
func CodeSlotAndKey(code string) (slot string, key []byte) {
	norm, ok := NormalizeRoomCode(code)
	if !ok {
		norm = strings.ToUpper(strings.TrimSpace(code))
	}
	slotSum := sha256.Sum256([]byte("jam-code-slot:" + norm))
	keySum := sha256.Sum256([]byte("jam-code-key:" + norm))
	return base64.RawURLEncoding.EncodeToString(slotSum[:]), keySum[:]
}

type sealedCodeEnvelope struct {
	Nonce string `json:"nonce"`
	CT    string `json:"ct"`
}

func sealRoomCodePayload(code, joinURL string) (slot string, body []byte, err error) {
	slot, key := CodeSlotAndKey(code)
	blk, err := aes.NewCipher(key)
	if err != nil {
		return "", nil, err
	}
	gcm, err := cipher.NewGCM(blk)
	if err != nil {
		return "", nil, err
	}
	nonce := make([]byte, gcm.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return "", nil, err
	}
	plain, err := json.Marshal(struct {
		JoinURL string `json:"joinUrl"`
	}{JoinURL: joinURL})
	if err != nil {
		return "", nil, err
	}
	ct := gcm.Seal(nil, nonce, plain, []byte("jam-code-v1:"+slot))
	raw, err := json.Marshal(sealedCodeEnvelope{
		Nonce: base64.RawURLEncoding.EncodeToString(nonce),
		CT:    base64.RawURLEncoding.EncodeToString(ct),
	})
	return slot, raw, err
}

func openRoomCodePayload(code string, raw []byte) (string, error) {
	slot, key := CodeSlotAndKey(code)
	var env sealedCodeEnvelope
	if err := json.Unmarshal(raw, &env); err != nil {
		return "", errors.New("invalid code envelope")
	}
	nonce, err := base64.RawURLEncoding.DecodeString(env.Nonce)
	if err != nil {
		return "", errors.New("invalid code nonce")
	}
	ct, err := base64.RawURLEncoding.DecodeString(env.CT)
	if err != nil {
		return "", errors.New("invalid code ciphertext")
	}
	blk, err := aes.NewCipher(key)
	if err != nil {
		return "", err
	}
	gcm, err := cipher.NewGCM(blk)
	if err != nil {
		return "", err
	}
	if len(nonce) != gcm.NonceSize() {
		return "", errors.New("invalid code nonce length")
	}
	plain, err := gcm.Open(nil, nonce, ct, []byte("jam-code-v1:"+slot))
	if err != nil {
		return "", errors.New("failed to decrypt room code")
	}
	var payload struct {
		JoinURL string `json:"joinUrl"`
	}
	if err := json.Unmarshal(plain, &payload); err != nil || strings.TrimSpace(payload.JoinURL) == "" {
		return "", errors.New("invalid decrypted room payload")
	}
	return strings.TrimSpace(payload.JoinURL), nil
}

// PublishRoomCode seals joinURL under code and posts the opaque ciphertext to <serverURL>/code/<slot>.
func PublishRoomCode(ctx context.Context, client *http.Client, serverURL, code, joinURL string) error {
	base := strings.TrimRight(strings.TrimSpace(serverURL), "/")
	if base == "" {
		return errors.New("signal server URL required")
	}
	slot, body, err := sealRoomCodePayload(code, joinURL)
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, base+"/code/"+slot, bytes.NewReader(body))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 {
		msg, _ := io.ReadAll(io.LimitReader(resp.Body, 256))
		return fmt.Errorf("publish room code status %d: %s", resp.StatusCode, strings.TrimSpace(string(msg)))
	}
	return nil
}

// ResolveRoomCode fetches and decrypts the sealed joinURL for a 6-character Jam room code.
func ResolveRoomCode(ctx context.Context, client *http.Client, serverURL, code string) (string, error) {
	base := strings.TrimRight(strings.TrimSpace(serverURL), "/")
	if base == "" {
		base = DefaultSignalURL
	}
	norm, ok := NormalizeRoomCode(code)
	if !ok {
		return "", errors.New("invalid room code")
	}
	slot, _ := CodeSlotAndKey(norm)
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, base+"/code/"+slot, nil)
	if err != nil {
		return "", err
	}
	resp, err := client.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotFound {
		return "", errors.New("room code not found or expired")
	}
	if resp.StatusCode >= 300 {
		msg, _ := io.ReadAll(io.LimitReader(resp.Body, 256))
		return "", fmt.Errorf("resolve room code status %d: %s", resp.StatusCode, strings.TrimSpace(string(msg)))
	}
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 4*1024))
	if err != nil {
		return "", err
	}
	return openRoomCodePayload(norm, raw)
}

// DeleteRoomCode best-effort removes a published short code when the host leaves.
func DeleteRoomCode(ctx context.Context, client *http.Client, serverURL, code string) {
	base := strings.TrimRight(strings.TrimSpace(serverURL), "/")
	norm, ok := NormalizeRoomCode(code)
	if base == "" || !ok {
		return
	}
	slot, _ := CodeSlotAndKey(norm)
	req, err := http.NewRequestWithContext(ctx, http.MethodDelete, base+"/code/"+slot, nil)
	if err != nil {
		return
	}
	resp, err := client.Do(req)
	if err == nil {
		_ = resp.Body.Close()
	}
}

func (r *RoomSession) roomCode() string {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.RoomCode
}

// clearRoomCode stops advertising the short code and tells the UI, which then offers only the
// full invite link (a code that never reached the server, or one already used, is never shown).
func (r *RoomSession) clearRoomCode() {
	r.mu.Lock()
	had := r.RoomCode != ""
	r.RoomCode = ""
	r.mu.Unlock()
	if had {
		r.emitEvent("room.code", map[string]any{"roomCode": ""})
	}
}

func (r *RoomSession) publishCodeAsync() {
	code := r.roomCode()
	if !r.IsHost || code == "" || strings.TrimSpace(r.cfg.SignalURL) == "" {
		return
	}
	go func() {
		pctx, pcancel := context.WithTimeout(r.ctx, 8*time.Second)
		defer pcancel()
		if err := PublishRoomCode(pctx, r.httpCli, r.cfg.SignalURL, code, r.JoinURL); err != nil && r.ctx.Err() == nil {
			r.clearRoomCode()
		}
	}()
}

// burnCodeAfterAdmit deletes the short code once the first guest is in: it has done its job.
func (r *RoomSession) burnCodeAfterAdmit() {
	code := r.roomCode()
	if !r.IsHost || code == "" {
		return
	}
	r.clearRoomCode()
	go func() {
		dctx, dcancel := context.WithTimeout(context.Background(), 4*time.Second)
		defer dcancel()
		DeleteRoomCode(dctx, r.httpCli, r.cfg.SignalURL, code)
	}()
}

func (r *RoomSession) deleteCodeBestEffort() {
	code := r.roomCode()
	if !r.IsHost || code == "" || strings.TrimSpace(r.cfg.SignalURL) == "" {
		return
	}
	dctx, dcancel := context.WithTimeout(context.Background(), 2*time.Second)
	DeleteRoomCode(dctx, r.httpCli, r.cfg.SignalURL, code)
	dcancel()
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
