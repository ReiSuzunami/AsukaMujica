package lt

import (
	"bytes"
	"context"
	"crypto/mldsa"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"
)

const (
	inviteMaxSkewMs     = 10 * 60 * 1000 // 10 minutes
	maxMailboxRespBytes = 64 * 1024
)

// SignedInvite is an ML-DSA-44 authenticated Phase 2 friend invite posted to H("lt-mailbox-v1:" || toPeerId).
// Structurally excludes roomSecret ("r="): the untrusted signaling server only sees roomSlot (which it
// already observes on /slot/<roomSlot>/offer) and cannot join because host admission requires the invited
// friend's mTLS ML-DSA-44 CertificateVerify proof.
type SignedInvite struct {
	InviteID   string `json:"inviteId"`
	FromPeerID string `json:"fromPeerId"`
	FromPubKey string `json:"fromPubKey"`
	ToPeerID   string `json:"toPeerId"`
	RoomSlot   string `json:"roomSlot"`
	HostPeerID string `json:"hostPeerId"`
	ServerURL  string `json:"serverUrl,omitempty"`
	SentAtMs   int64  `json:"sentAtMs"`
	Sig        string `json:"sig"`
}

func inviteSignBytes(inv SignedInvite) []byte {
	return []byte(
		"lt-invite-v2:" + inv.InviteID + "\n" +
			inv.ToPeerID + "\n" +
			inv.RoomSlot + "\n" +
			inv.HostPeerID + "\n" +
			inv.ServerURL + "\n" +
			strconv.FormatInt(inv.SentAtMs, 10),
	)
}

func newInviteID() string {
	b := make([]byte, 12)
	_, _ = rand.Read(b)
	return "inv_" + base64.RawURLEncoding.EncodeToString(b)
}

// SignInvite creates a zero-secret ML-DSA-44 signed friend invite endorsed by the sender's persistent identity
// and bound to the recipient's peerId plus the room's ephemeral hostPeerId & roomSlot.
func SignInvite(senderPersistentID *Identity, toPeerID, roomSlot, hostPeerID, serverURL string, sentAtMs int64) (SignedInvite, error) {
	if senderPersistentID == nil || senderPersistentID.Alg != AlgMLDSA44 {
		return SignedInvite{}, errors.New("ML-DSA-44 persistent identity required for friend invite")
	}
	if len(toPeerID) != 43 || len(roomSlot) != 43 || len(hostPeerID) != 43 {
		return SignedInvite{}, errors.New("invalid peerId or roomSlot length")
	}
	sk, ok := senderPersistentID.TLSCert.PrivateKey.(*mldsa.PrivateKey)
	if !ok {
		return SignedInvite{}, errors.New("missing ML-DSA-44 private key")
	}
	inv := SignedInvite{
		InviteID:   newInviteID(),
		FromPeerID: senderPersistentID.PeerID,
		FromPubKey: base64.RawURLEncoding.EncodeToString(senderPersistentID.RawPub),
		ToPeerID:   toPeerID,
		RoomSlot:   roomSlot,
		HostPeerID: hostPeerID,
		ServerURL:  strings.TrimSpace(serverURL),
		SentAtMs:   sentAtMs,
	}
	sig, err := sk.Sign(rand.Reader, inviteSignBytes(inv), &mldsa.Options{})
	if err != nil {
		return SignedInvite{}, fmt.Errorf("sign invite: %w", err)
	}
	inv.Sig = base64.RawURLEncoding.EncodeToString(sig)
	return inv, nil
}

// VerifyInvite verifies ML-DSA-44 signature, canonical PeerID binding, recipient binding,
// roomSlot/hostPeerId format, timestamp freshness, and local friend allowlist.
func VerifyInvite(inv SignedInvite, expectedToPeerID string, allowedFromPeers map[string]bool, nowMs int64) error {
	if inv.InviteID == "" || len(inv.InviteID) > 48 {
		return errors.New("invalid inviteId")
	}
	if inv.ToPeerID != expectedToPeerID {
		return errors.New("invite recipient mismatch")
	}
	if len(inv.FromPeerID) != 43 || len(inv.RoomSlot) != 43 || len(inv.HostPeerID) != 43 {
		return errors.New("invalid peerId or roomSlot")
	}
	if allowedFromPeers != nil && !allowedFromPeers[inv.FromPeerID] {
		return errors.New("sender not in local friend table")
	}
	skew := nowMs - inv.SentAtMs
	if skew < -inviteMaxSkewMs || skew > inviteMaxSkewMs {
		return errors.New("invite timestamp out of freshness window")
	}
	rawPub, err := base64.RawURLEncoding.DecodeString(inv.FromPubKey)
	if err != nil {
		return errors.New("invalid sender public key encoding")
	}
	if PeerID(AlgMLDSA44, rawPub) != inv.FromPeerID {
		return errors.New("sender public key does not hash to fromPeerId")
	}
	pk, err := mldsa.NewPublicKey(mldsa.MLDSA44(), rawPub)
	if err != nil {
		return errors.New("invalid ML-DSA-44 public key")
	}
	sig, err := base64.RawURLEncoding.DecodeString(inv.Sig)
	if err != nil {
		return errors.New("invalid signature encoding")
	}
	if err := mldsa.Verify(pk, inviteSignBytes(inv), sig, nil); err != nil {
		return errors.New("invalid ML-DSA-44 invite signature")
	}
	return nil
}

// SendFriendInvite signs and posts a zero-secret invite to the friend's hashed foreground mailbox.
func SendFriendInvite(
	ctx context.Context,
	cli *http.Client,
	signalURL string,
	senderPersistentID *Identity,
	toPeerID, roomSlot, hostPeerID string,
) error {
	if cli == nil {
		cli = &http.Client{Timeout: 10 * time.Second}
	}
	base := strings.TrimRight(strings.TrimSpace(signalURL), "/")
	if base == "" {
		base = DefaultSignalURL
	}
	inv, err := SignInvite(senderPersistentID, toPeerID, roomSlot, hostPeerID, base, time.Now().UnixMilli())
	if err != nil {
		return err
	}
	raw, err := json.Marshal(inv)
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, base+"/mailbox/"+MailboxSlot(toPeerID), bytes.NewReader(raw))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := cli.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 {
		return fmt.Errorf("mailbox POST status %d", resp.StatusCode)
	}
	return nil
}

// PollFriendInvites long-polls the local peer's hashed foreground mailbox, tolerating individual
// malformed entries so poison payloads can never freeze cursor advancement, and returns only
// cryptographically verified invites from peerIds present in allowedFromPeers.
func PollFriendInvites(
	ctx context.Context,
	cli *http.Client,
	signalURL, myPeerID string,
	afterSeq int64,
	allowedFromPeers map[string]bool,
) ([]SignedInvite, int64, bool, error) {
	if cli == nil {
		cli = &http.Client{Timeout: 20 * time.Second}
	}
	base := strings.TrimRight(strings.TrimSpace(signalURL), "/")
	if base == "" {
		base = DefaultSignalURL
	}
	endpoint := fmt.Sprintf("%s/mailbox/%s?after=%d", base, MailboxSlot(myPeerID), afterSeq)
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
	if err != nil {
		return nil, afterSeq, false, err
	}
	resp, err := cli.Do(req)
	if err != nil {
		return nil, afterSeq, false, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusRequestTimeout {
		return nil, afterSeq, true, nil
	}
	if resp.StatusCode >= 300 {
		return nil, afterSeq, false, fmt.Errorf("mailbox GET status %d", resp.StatusCode)
	}
	var payload struct {
		Seq     int64             `json:"seq"`
		Invites []json.RawMessage `json:"invites"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, maxMailboxRespBytes)).Decode(&payload); err != nil {
		return nil, afterSeq, false, err
	}
	nowMs := time.Now().UnixMilli()
	valid := make([]SignedInvite, 0, len(payload.Invites))
	for _, rawInv := range payload.Invites {
		var inv SignedInvite
		if json.Unmarshal(rawInv, &inv) != nil {
			continue
		}
		if VerifyInvite(inv, myPeerID, allowedFromPeers, nowMs) == nil {
			valid = append(valid, inv)
		}
	}
	nextSeq := payload.Seq
	if nextSeq == 0 {
		nextSeq = afterSeq
	}
	return valid, nextSeq, false, nil
}
