package lt

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestPersistentIdentityFromSeedIsDeterministic(t *testing.T) {
	seed := make([]byte, 32)
	_, _ = rand.Read(seed)

	id1, err := GenerateIdentityFromSeed(AlgMLDSA44, seed)
	if err != nil {
		t.Fatal(err)
	}
	id2, err := GenerateIdentityFromSeed(AlgMLDSA44, seed)
	if err != nil {
		t.Fatal(err)
	}
	if id1.PeerID != id2.PeerID || string(id1.RawPub) != string(id2.RawPub) {
		t.Fatalf("seed identity not deterministic: %s vs %s", id1.PeerID, id2.PeerID)
	}
	seed2 := append([]byte(nil), seed...)
	seed2[0] ^= 0xFF
	id3, err := GenerateIdentityFromSeed(AlgMLDSA44, seed2)
	if err != nil {
		t.Fatal(err)
	}
	if id3.PeerID == id1.PeerID {
		t.Fatal("distinct seeds collided")
	}
}

func TestZeroSecretFriendInviteVerificationPoisonToleranceAndMTLSAdmission(t *testing.T) {
	alicePersistent, _ := GenerateIdentity(AlgMLDSA44)
	aliceEphemeralHost, _ := GenerateIdentity(AlgMLDSA44)
	bobPersistent, _ := GenerateIdentity(AlgMLDSA44)
	mallory, _ := GenerateIdentity(AlgMLDSA44)

	roomSecret := []byte("super-secret-16b")
	roomSlot := RoomSlot(roomSecret)
	secretB64 := base64.RawURLEncoding.EncodeToString(roomSecret)
	now := time.Now().UnixMilli()

	inv, err := SignInvite(alicePersistent, bobPersistent.PeerID, roomSlot, aliceEphemeralHost.PeerID, "https://lt.example.com", now)
	if err != nil {
		t.Fatalf("SignInvite failed: %v", err)
	}
	allowed := map[string]bool{alicePersistent.PeerID: true}
	if err := VerifyInvite(inv, bobPersistent.PeerID, allowed, now+1000); err != nil {
		t.Fatalf("valid invite rejected: %v", err)
	}
	// Tampered roomSlot fails ML-DSA-44 verification.
	tampered := inv
	tampered.RoomSlot = RoomSlot([]byte("other-secret-16b"))
	if err := VerifyInvite(tampered, bobPersistent.PeerID, allowed, now+1000); err == nil {
		t.Fatal("expected tampered roomSlot to fail verification")
	}
	// Stranger (not in local friend table) is rejected.
	strangerInv, _ := SignInvite(mallory, bobPersistent.PeerID, roomSlot, mallory.PeerID, "https://lt.example.com", now)
	if err := VerifyInvite(strangerInv, bobPersistent.PeerID, allowed, now+1000); err == nil {
		t.Fatal("expected non-friend invite to be rejected")
	}
	// Wrong recipient or stale timestamp fails.
	if err := VerifyInvite(inv, mallory.PeerID, allowed, now+1000); err == nil {
		t.Fatal("expected wrong recipient to fail")
	}
	if err := VerifyInvite(inv, bobPersistent.PeerID, allowed, now+15*60*1000); err == nil {
		t.Fatal("expected expired invite to fail")
	}

	// Verify mailbox POST body NEVER contains roomSecret or "r=", and PollFriendInvites skips poison JSON items.
	var stored []json.RawMessage
	var postedBody string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		wantPath := "/mailbox/" + MailboxSlot(bobPersistent.PeerID)
		if !strings.HasPrefix(r.URL.Path, wantPath) {
			http.Error(w, "wrong path", 404)
			return
		}
		if r.Method == http.MethodPost {
			raw, _ := io.ReadAll(r.Body)
			postedBody = string(raw)
			stored = append(stored, json.RawMessage(raw))
			_ = json.NewEncoder(w).Encode(map[string]any{"seq": len(stored)})
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"seq": len(stored), "invites": stored})
	}))
	defer srv.Close()

	ctx := context.Background()
	if err := SendFriendInvite(ctx, srv.Client(), srv.URL, alicePersistent, bobPersistent.PeerID, roomSlot, aliceEphemeralHost.PeerID); err != nil {
		t.Fatalf("SendFriendInvite: %v", err)
	}
	if strings.Contains(postedBody, secretB64) || strings.Contains(postedBody, "r=") || strings.Contains(postedBody, "joinUrl") {
		t.Fatalf("mailbox POST leaked roomSecret or joinUrl: %s", postedBody)
	}
	// Inject primitive poison JSON and stranger invite alongside Alice's valid invite.
	strangerRaw, _ := json.Marshal(strangerInv)
	stored = append(stored, json.RawMessage(`123`), json.RawMessage(`"poison"`), strangerRaw)

	got, seq, timedOut, err := PollFriendInvites(ctx, srv.Client(), srv.URL, bobPersistent.PeerID, 0, allowed)
	if err != nil || timedOut || seq != 4 || len(got) != 1 || got[0].FromPeerID != alicePersistent.PeerID {
		t.Fatalf("PollFriendInvites mismatch: got=%+v seq=%d timedOut=%v err=%v", got, seq, timedOut, err)
	}

	// Verify mTLS friend admission: invited Bob succeeds without roomSecret; eavesdropper Mallory is rejected!
	testCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	invited := map[string]bool{bobPersistent.PeerID: true}

	// 1. Bob (invited friend) connects with nil roomSecret -> ADMITTED via mTLS CertificateVerify!
	{
		hICE, gICE, hAg, gAg := mustPairLoopbackICE(t, testCtx)
		var wg sync.WaitGroup
		var hSess, gSess *PeerSession
		var hErr, gErr error
		wg.Add(2)
		go func() {
			defer wg.Done()
			hSess, hErr = AcceptQUICOverICEWithInvites(testCtx, hAg, hICE, aliceEphemeralHost, roomSecret, "", invited)
		}()
		go func() {
			defer wg.Done()
			gSess, gErr = DialQUICOverICE(testCtx, gAg, gICE, bobPersistent, aliceEphemeralHost.PeerID, nil)
		}()
		wg.Wait()
		if hSess != nil {
			_ = hSess.Close()
		}
		if gSess != nil {
			_ = gSess.Close()
		}
		if hErr != nil || gErr != nil {
			t.Fatalf("invited friend mTLS admission failed: hErr=%v gErr=%v", hErr, gErr)
		}
	}

	// 2. Mallory steals roomSlot & hostPeerID from mailbox and tries kind:"friend" -> REJECTED!
	{
		subCtx, subCancel := context.WithTimeout(testCtx, 4*time.Second)
		hICE, gICE, hAg, gAg := mustPairLoopbackICE(t, subCtx)
		var wg sync.WaitGroup
		var hErr, gErr error
		wg.Add(2)
		go func() {
			defer wg.Done()
			s, err := AcceptQUICOverICEWithInvites(subCtx, hAg, hICE, aliceEphemeralHost, roomSecret, "", invited)
			if s != nil {
				_ = s.Close()
			}
			hErr = err
		}()
		go func() {
			defer wg.Done()
			s, err := DialQUICOverICE(subCtx, gAg, gICE, mallory, aliceEphemeralHost.PeerID, nil)
			if s != nil {
				_ = s.Close()
			}
			gErr = err
		}()
		wg.Wait()
		subCancel()
		if hErr == nil || gErr == nil {
			t.Fatalf("expected uninvited eavesdropper Mallory to be rejected: hErr=%v gErr=%v", hErr, gErr)
		}
	}
}
