package lt

import (
	"bytes"
	"context"
	"crypto/rand"
	"errors"
	"io"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func setupPairedSessions(t *testing.T, ctx context.Context) (*PeerSession, *PeerSession) {
	t.Helper()
	hICE, gICE, hAg, gAg := mustPairLoopbackICE(t, ctx)
	hostID, err := GenerateIdentity(AlgMLDSA44)
	if err != nil {
		t.Fatal(err)
	}
	guestID, err := GenerateIdentity(AlgMLDSA44)
	if err != nil {
		t.Fatal(err)
	}
	secret := []byte("blob-test-secret")
	var hSess, gSess *PeerSession
	var hErr, gErr error
	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		hSess, hErr = AcceptQUICOverICE(ctx, hAg, hICE, hostID, secret)
	}()
	go func() {
		defer wg.Done()
		gSess, gErr = DialQUICOverICE(ctx, gAg, gICE, guestID, hostID.PeerID, secret)
	}()
	wg.Wait()
	if hErr != nil || gErr != nil {
		t.Fatalf("paired sessions failed: hErr=%v gErr=%v", hErr, gErr)
	}
	t.Cleanup(func() {
		_ = hSess.Close()
		_ = gSess.Close()
	})
	return hSess, gSess
}

// TestLtBlobTailingAndSlowReceiverTrackSwitch verifies:
// 1. Watermark tailing while blob is filling (never treats catch-up as EOF).
// 2. Slow receiver track switch cancels remote reader cleanly without stalling local filler.
// 3. Immediately switching to blob_2 streams to exact byte-for-byte completion.
func TestLtBlobTailingAndSlowReceiverTrackSwitch(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	hostSess, guestSess := setupPairedSessions(t, ctx)
	reg := NewBlobRegistry()
	defer reg.RevokeAll()

	tmpDir := t.TempDir()

	var activeServers atomic.Int32
	serveDone := make(chan error, 8)
	go func() {
		for {
			st, err := hostSess.Conn.AcceptStream(ctx)
			if err != nil {
				return
			}
			activeServers.Add(1)
			go func() {
				defer activeServers.Add(-1)
				serveDone <- reg.ServeBlobStream(ctx, st, hostSess.RemotePeer)
			}()
		}
	}()

	// --- Blob 1: 2 MiB filled steadily; receiver cancels midway (track switch) ---
	blob1Path := filepath.Join(tmpDir, "src_b1.bin")
	blob1Data := make([]byte, 2<<20)
	_, _ = rand.Read(blob1Data)
	f1, err := os.Create(blob1Path)
	if err != nil {
		t.Fatal(err)
	}
	entry1 := reg.Register("b1", blob1Path, "audio/mpeg")

	fillerDone := make(chan time.Duration, 1)
	go func() {
		t0 := time.Now()
		const chunk = 64 * 1024
		var written int64
		for off := 0; off < len(blob1Data); off += chunk {
			end := off + chunk
			if end > len(blob1Data) {
				end = len(blob1Data)
			}
			_, _ = f1.Write(blob1Data[off:end])
			written = int64(end)
			entry1.UpdateProgress(written)
			time.Sleep(2 * time.Millisecond)
		}
		_ = f1.Close()
		entry1.MarkDone(written)
		fillerDone <- time.Since(t0)
	}()

	pull1Ctx, pull1Cancel := context.WithCancel(ctx)
	var pulledB1 atomic.Int64
	pull1ErrCh := make(chan error, 1)
	go func() {
		dst1 := filepath.Join(tmpDir, "dst_b1.bin")
		_, err := PullBlob(pull1Ctx, guestSess.Conn, "b1", dst1, int64(len(blob1Data)), MaxAudioBlobBytes, func(p PullProgress) {
			pulledB1.Store(p.WrittenBytes)
			if p.WrittenBytes >= 128*1024 {
				pull1Cancel()
			} else {
				time.Sleep(15 * time.Millisecond)
			}
		})
		pull1ErrCh <- err
	}()

	select {
	case err := <-pull1ErrCh:
		if err == nil {
			t.Fatalf("expected cancelled pull for b1, got nil")
		}
	case <-time.After(5 * time.Second):
		t.Fatal("timed out waiting for cancelled pull b1")
	}

	tRevoke := time.Now()
	reg.Revoke("b1")
	select {
	case <-serveDone:
		if dt := time.Since(tRevoke); dt > 500*time.Millisecond {
			t.Errorf("source reader took too long to exit after cancel/revoke: %v", dt)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("source reader leaked after cancel/revoke")
	}

	select {
	case fillDur := <-fillerDone:
		t.Logf("local filler finished 2 MiB in %v despite slow/cancelled receiver (pulled=%dB)", fillDur.Round(time.Millisecond), pulledB1.Load())
		if fillDur > 1*time.Second {
			t.Errorf("local filler appears stalled: %v", fillDur)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("local filler stalled")
	}

	// --- Blob 2: 512 KiB tailed live while filling, must transfer byte-for-byte ---
	blob2Path := filepath.Join(tmpDir, "src_b2.bin")
	blob2Data := make([]byte, 512*1024)
	_, _ = rand.Read(blob2Data)
	f2, err := os.Create(blob2Path)
	if err != nil {
		t.Fatal(err)
	}
	entry2 := reg.Register("b2", blob2Path, "audio/mpeg")
	go func() {
		const chunk = 32 * 1024
		var written int64
		for off := 0; off < len(blob2Data); off += chunk {
			end := off + chunk
			if end > len(blob2Data) {
				end = len(blob2Data)
			}
			_, _ = f2.Write(blob2Data[off:end])
			written = int64(end)
			entry2.UpdateProgress(written)
			time.Sleep(5 * time.Millisecond)
		}
		_ = f2.Close()
		entry2.MarkDone(written)
	}()

	dst2 := filepath.Join(tmpDir, "dst_b2.bin")
	var lastState BlobState
	n, err := PullBlob(ctx, guestSess.Conn, "b2", dst2, int64(len(blob2Data)), MaxAudioBlobBytes, func(p PullProgress) {
		lastState = p.State
	})
	if err != nil {
		t.Fatalf("PullBlob(b2) failed: %v", err)
	}
	if err := <-serveDone; err != nil {
		t.Fatalf("ServeBlobStream(b2) failed: %v", err)
	}
	if n != int64(len(blob2Data)) || lastState != BlobDone {
		t.Fatalf("b2 incomplete: n=%d state=%s", n, lastState)
	}
	got2, err := os.ReadFile(dst2)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(got2, blob2Data) {
		t.Fatal("b2 bytes mismatch after live tailing transfer")
	}
}

// TestLtBlobHostFirstRevokeUnblocksBlockedWriter verifies the exact stalled-receiver scenario:
// receiver stops reading so ServeBlobStream blocks in stream.Write on QUIC flow control,
// then host invokes Revoke() first -> CancelWrite(ErrCodeGone) must unblock ServeBlobStream promptly.
func TestLtBlobHostFirstRevokeUnblocksBlockedWriter(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	hostSess, guestSess := setupPairedSessions(t, ctx)
	reg := NewBlobRegistry()
	defer reg.RevokeAll()

	tmpDir := t.TempDir()
	// 16 MiB file exceeds QUIC initial stream flow-control window (~512 KiB - 6 MiB),
	// guaranteeing ServeBlobStream blocks inside stream.Write when receiver stops reading.
	bigPath := filepath.Join(tmpDir, "stalled_16m.bin")
	if err := os.WriteFile(bigPath, make([]byte, 16<<20), 0o600); err != nil {
		t.Fatal(err)
	}
	entry := reg.Register("b_stalled", bigPath, "audio/mpeg")
	entry.MarkDone(16 << 20)

	serveDone := make(chan error, 1)
	go func() {
		st, err := hostSess.Conn.AcceptStream(ctx)
		if err != nil {
			serveDone <- err
			return
		}
		serveDone <- reg.ServeBlobStream(ctx, st, hostSess.RemotePeer)
	}()

	// Guest opens pull stream, reads 4 KiB, then intentionally stalls (stops reading).
	st, err := guestSess.Conn.OpenStreamSync(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := st.Write([]byte(`{"blobId":"b_stalled"}` + "\n")); err != nil {
		t.Fatal(err)
	}
	_ = st.Close()

	first := make([]byte, 4096)
	if _, err := io.ReadFull(st, first); err != nil {
		t.Fatalf("read initial 4 KiB: %v", err)
	}
	// Let source fill the QUIC send/flow-control window and block in stream.Write.
	time.Sleep(150 * time.Millisecond)

	tRevoke := time.Now()
	reg.Revoke("b_stalled")

	select {
	case err := <-serveDone:
		dt := time.Since(tRevoke)
		t.Logf("host-first Revoke unblocked flow-controlled ServeBlobStream in %v (err=%v)", dt.Round(time.Millisecond), err)
		if dt > 300*time.Millisecond {
			t.Fatalf("host-first Revoke took too long to unblock writer: %v", dt)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("ServeBlobStream wedged in flow-controlled stream.Write after host Revoke")
	}

	// Drain until receiver observes RESET(ErrCodeGone).
	_, readErr := io.Copy(io.Discard, st)
	if readErr == nil {
		t.Fatal("expected stream reset error on stalled receiver after host Revoke")
	}
}

func TestLtBlobReplacementPullAndLengthCheck(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	hostSess, guestSess := setupPairedSessions(t, ctx)
	reg := NewBlobRegistry()
	defer reg.RevokeAll()

	go func() {
		for {
			st, err := hostSess.Conn.AcceptStream(ctx)
			if err != nil {
				return
			}
			go func() {
				_ = reg.ServeBlobStream(ctx, st, hostSess.RemotePeer)
			}()
		}
	}()

	tmpDir := t.TempDir()

	// 1. Pulling nonexistent / unauthorized blobId must return typed ErrBlobGone.
	_, err := PullBlob(ctx, guestSess.Conn, "b_unknown", filepath.Join(tmpDir, "u.bin"), 0, 1024, nil)
	if !errors.Is(err, ErrBlobGone) {
		t.Fatalf("expected ErrBlobGone for unauthorized blobId, got %v", err)
	}

	// 2. Clean FIN shorter than expectedLength must transition to BlobAborted.
	shortPath := filepath.Join(tmpDir, "short.bin")
	if err := os.WriteFile(shortPath, make([]byte, 4096), 0o600); err != nil {
		t.Fatal(err)
	}
	eShort := reg.Register("b_short", shortPath, "audio/mpeg")
	eShort.MarkDone(4096)

	var shortState BlobState
	_, err = PullBlob(ctx, guestSess.Conn, "b_short", filepath.Join(tmpDir, "dst_short.bin"), 8192, MaxAudioBlobBytes, func(p PullProgress) {
		shortState = p.State
	})
	if err == nil || shortState != BlobAborted {
		t.Fatalf("expected length-mismatch abort on FIN, got err=%v state=%s", err, shortState)
	}

	// 3. Size cap violation aborts cleanly.
	bigPath := filepath.Join(tmpDir, "big.bin")
	if err := os.WriteFile(bigPath, make([]byte, 64*1024), 0o600); err != nil {
		t.Fatal(err)
	}
	eBig := reg.Register("b_big", bigPath, "audio/mpeg")
	eBig.MarkDone(64 * 1024)

	var bigState BlobState
	_, err = PullBlob(ctx, guestSess.Conn, "b_big", filepath.Join(tmpDir, "dst_big.bin"), 0, 16*1024, func(p PullProgress) {
		bigState = p.State
	})
	if err == nil || bigState != BlobAborted {
		t.Fatalf("expected size-cap abort, got err=%v state=%s", err, bigState)
	}

	// 4. Replacement pull from same peer cancels stale pull instead of failing with 0x409.
	repPath := filepath.Join(tmpDir, "rep.bin")
	repData := bytes.Repeat([]byte("R"), 128*1024)
	if err := os.WriteFile(repPath, repData, 0o600); err != nil {
		t.Fatal(err)
	}
	eRep := reg.Register("b_rep", repPath, "audio/mpeg")
	eRep.MarkDone(int64(len(repData)))

	// Open first stream and stall it without closing.
	stOld, err := guestSess.Conn.OpenStreamSync(ctx)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = stOld.Write([]byte(`{"blobId":"b_rep"}` + "\n"))
	_ = stOld.Close()
	buf := make([]byte, 1024)
	_, _ = io.ReadFull(stOld, buf)

	// Immediately issue replacement pull from same peer — must succeed cleanly!
	dstRep := filepath.Join(tmpDir, "dst_rep.bin")
	n, err := PullBlob(ctx, guestSess.Conn, "b_rep", dstRep, int64(len(repData)), MaxAudioBlobBytes, nil)
	if err != nil || n != int64(len(repData)) {
		t.Fatalf("replacement pull failed: n=%d err=%v", n, err)
	}
}
