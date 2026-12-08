package lt

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"time"

	"github.com/quic-go/quic-go"
)

// BlobState represents the explicit 3-state lifecycle of an LtBlob.
// File length is a watermark, never EOF.
type BlobState string

const (
	BlobFilling BlobState = "filling"
	BlobDone    BlobState = "done"
	BlobAborted BlobState = "aborted"

	MaxAudioBlobBytes = 100 << 20 // 100 MiB

	ErrCodeGone     quic.StreamErrorCode = 0x410
	ErrCodeTooLarge quic.StreamErrorCode = 0x413
	ErrCodeCancel   quic.StreamErrorCode = 0x499
	ErrCodeDupPull  quic.StreamErrorCode = 0x409

	maxPullHeaderBytes = 4096
)

// ErrBlobGone indicates the source revoked or dropped the requested blobId (RESET(gone));
// receivers must NOT retry and instead follow the latest snapshot.
var ErrBlobGone = errors.New("blob gone")

type blobPullReq struct {
	BlobID string `json:"blobId"`
}

type activePull struct {
	token  uint64
	cancel context.CancelFunc
}

// BlobEntry tracks one append-only LtBlob file on the source peer.
type BlobEntry struct {
	BlobID string
	Path   string
	Mime   string

	mu           sync.Mutex
	cond         *sync.Cond
	writtenBytes int64
	state        BlobState
	nextToken    uint64
	activePulls  map[string]activePull
}

func newBlobEntry(blobID, path, mime string) *BlobEntry {
	e := &BlobEntry{
		BlobID:      blobID,
		Path:        path,
		Mime:        mime,
		state:       BlobFilling,
		activePulls: make(map[string]activePull),
	}
	e.cond = sync.NewCond(&e.mu)
	return e
}

// UpdateProgress advances writtenBytes and wakes any waiting readers.
func (e *BlobEntry) UpdateProgress(writtenBytes int64) {
	e.mu.Lock()
	if writtenBytes > e.writtenBytes {
		e.writtenBytes = writtenBytes
	}
	e.cond.Broadcast()
	e.mu.Unlock()
}

// MarkDone transitions the blob from filling -> done and wakes all readers.
func (e *BlobEntry) MarkDone(finalBytes int64) {
	e.mu.Lock()
	if e.state == BlobFilling {
		if finalBytes > e.writtenBytes {
			e.writtenBytes = finalBytes
		}
		e.state = BlobDone
	}
	e.cond.Broadcast()
	e.mu.Unlock()
}

// MarkAborted transitions the blob to aborted, cancels active stream pulls, and wakes all readers.
func (e *BlobEntry) MarkAborted() {
	e.mu.Lock()
	e.state = BlobAborted
	cancels := make([]context.CancelFunc, 0, len(e.activePulls))
	for _, ap := range e.activePulls {
		cancels = append(cancels, ap.cancel)
	}
	e.cond.Broadcast()
	e.mu.Unlock()

	for _, fn := range cancels {
		fn()
	}
}

func (e *BlobEntry) snapshot() (int64, BlobState) {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.writtenBytes, e.state
}

// BlobRegistry is the source-side in-memory registry authorizing blob.pull requests.
// Wire blobIds are never mapped directly to filesystem paths.
type BlobRegistry struct {
	mu      sync.RWMutex
	entries map[string]*BlobEntry
}

func NewBlobRegistry() *BlobRegistry {
	return &BlobRegistry{
		entries: make(map[string]*BlobEntry),
	}
}

// Register registers a new blob entry and returns it for progress updates.
func (r *BlobRegistry) Register(blobID, path, mime string) *BlobEntry {
	e := newBlobEntry(blobID, path, mime)
	r.mu.Lock()
	r.entries[blobID] = e
	r.mu.Unlock()
	return e
}

// Get retrieves an authorized blob entry if currently referenced.
func (r *BlobRegistry) Get(blobID string) (*BlobEntry, bool) {
	r.mu.RLock()
	e, ok := r.entries[blobID]
	r.mu.RUnlock()
	return e, ok
}

// Revoke removes a blob from the registry and immediately aborts active pulls.
func (r *BlobRegistry) Revoke(blobID string) {
	r.mu.Lock()
	e, ok := r.entries[blobID]
	delete(r.entries, blobID)
	r.mu.Unlock()
	if ok {
		e.MarkAborted()
	}
}

// RevokeAll aborts and removes all registered blobs.
func (r *BlobRegistry) RevokeAll() {
	r.mu.Lock()
	entries := make([]*BlobEntry, 0, len(r.entries))
	for id, e := range r.entries {
		entries = append(entries, e)
		delete(r.entries, id)
	}
	r.mu.Unlock()
	for _, e := range entries {
		e.MarkAborted()
	}
}

// ServeBlobStream handles one bidirectional QUIC blob.pull stream on the source peer.
// It runs an independent ReadAt tailing loop so slow receivers never backpressure local filling,
// and calls CancelWrite(ErrCodeGone) immediately on revoke to unblock flow-controlled writes.
func (r *BlobRegistry) ServeBlobStream(ctx context.Context, stream *quic.Stream, peerID string) error {
	// Bound request header read in both size and duration (and cancel with ctx).
	_ = stream.SetReadDeadline(time.Now().Add(5 * time.Second))
	stopHdrCancel := context.AfterFunc(ctx, func() {
		stream.CancelRead(ErrCodeGone)
		stream.CancelWrite(ErrCodeGone)
	})
	br := bufio.NewReaderSize(io.LimitReader(stream, maxPullHeaderBytes), maxPullHeaderBytes)
	line, err := br.ReadBytes('\n')
	stopHdrCancel()
	_ = stream.SetReadDeadline(time.Time{})
	if err != nil {
		stream.CancelWrite(ErrCodeGone)
		return fmt.Errorf("read pull header: %w", err)
	}
	var req blobPullReq
	if err := json.Unmarshal(line, &req); err != nil || req.BlobID == "" {
		stream.CancelWrite(ErrCodeGone)
		return errors.New("invalid pull request")
	}

	entry, ok := r.Get(req.BlobID)
	if !ok {
		stream.CancelWrite(ErrCodeGone)
		return fmt.Errorf("blob %s not authorized", req.BlobID)
	}

	// Cap at 1 in-flight pull per (peer, blobId): if the same peer opens a replacement
	// pull before the previous goroutine finishes unwinding, cancel the old one cleanly.
	pullCtx, cancel := context.WithCancel(ctx)
	defer cancel()

	var replacedCancel context.CancelFunc
	entry.mu.Lock()
	if entry.state == BlobAborted {
		entry.mu.Unlock()
		stream.CancelWrite(ErrCodeGone)
		return errors.New("blob aborted")
	}
	if prev, dup := entry.activePulls[peerID]; dup {
		replacedCancel = prev.cancel
	}
	entry.nextToken++
	myToken := entry.nextToken
	entry.activePulls[peerID] = activePull{token: myToken, cancel: cancel}
	entry.mu.Unlock()

	if replacedCancel != nil {
		replacedCancel()
	}

	defer func() {
		entry.mu.Lock()
		if cur, ok := entry.activePulls[peerID]; ok && cur.token == myToken {
			delete(entry.activePulls, peerID)
		}
		entry.mu.Unlock()
	}()

	// Immediately unblock BOTH cond waiters AND any flow-controlled stream.Write
	// when pullCtx is cancelled (revoke/replacement/room exit) or receiver sends CancelRead.
	// Guard CancelWrite with finished so normal stream.Close() FIN cannot race with defer cancel().
	var finished atomic.Bool
	doneWatch := make(chan struct{})
	defer func() {
		finished.Store(true)
		close(doneWatch)
	}()
	go func() {
		select {
		case <-pullCtx.Done():
			if !finished.Load() {
				stream.CancelWrite(ErrCodeGone)
			}
		case <-stream.Context().Done():
			if !finished.Load() {
				cancel()
			}
		case <-doneWatch:
			return
		}
		entry.mu.Lock()
		entry.cond.Broadcast()
		entry.mu.Unlock()
	}()

	f, err := os.Open(entry.Path)
	if err != nil {
		stream.CancelWrite(ErrCodeGone)
		return fmt.Errorf("open blob file: %w", err)
	}
	defer f.Close()

	buf := make([]byte, 32*1024)
	var offset int64

	for {
		entry.mu.Lock()
		for offset >= entry.writtenBytes && entry.state == BlobFilling && pullCtx.Err() == nil && stream.Context().Err() == nil {
			entry.cond.Wait()
		}
		avail := entry.writtenBytes
		state := entry.state
		entry.mu.Unlock()

		if state == BlobAborted {
			stream.CancelWrite(ErrCodeGone)
			return errors.New("blob revoked/aborted")
		}
		if pullCtx.Err() != nil || stream.Context().Err() != nil {
			stream.CancelWrite(ErrCodeGone)
			return context.Canceled
		}

		if offset < avail {
			toRead := int64(len(buf))
			if avail-offset < toRead {
				toRead = avail - offset
			}
			n, rerr := f.ReadAt(buf[:toRead], offset)
			if n > 0 {
				if _, werr := stream.Write(buf[:n]); werr != nil {
					return werr
				}
				offset += int64(n)
			}
			if rerr != nil {
				if errors.Is(rerr, io.EOF) && n == 0 {
					// Physical file ended below published watermark -> abort rather than spinning.
					stream.CancelWrite(ErrCodeGone)
					return fmt.Errorf("blob file truncated below watermark (offset=%d avail=%d)", offset, avail)
				}
				if !errors.Is(rerr, io.EOF) {
					stream.CancelWrite(ErrCodeGone)
					return rerr
				}
			}
			continue
		}

		if state == BlobDone && offset >= avail {
			finished.Store(true)
			return stream.Close() // FIN = done
		}
	}
}

// PullProgress reports receiver-side LtBlob watermark & state transitions.
type PullProgress struct {
	WrittenBytes int64
	State        BlobState
}

// PullBlob opens a bidirectional QUIC stream, requests blobID, and streams bytes
// sequentially into destPath. If expectedLength > 0, clean FIN with mismatched byte
// count transitions to BlobAborted. Source RESET(ErrCodeGone) returns ErrBlobGone.
func PullBlob(
	ctx context.Context,
	conn *quic.Conn,
	blobID string,
	destPath string,
	expectedLength int64,
	maxBytes int64,
	onProgress func(PullProgress),
) (int64, error) {
	if maxBytes <= 0 {
		maxBytes = MaxAudioBlobBytes
	}
	if expectedLength > maxBytes {
		return 0, fmt.Errorf("expected blob length %d exceeds max %d", expectedLength, maxBytes)
	}
	if err := os.MkdirAll(filepath.Dir(destPath), 0o700); err != nil {
		return 0, err
	}

	stream, err := conn.OpenStreamSync(ctx)
	if err != nil {
		return 0, fmt.Errorf("open pull stream: %w", err)
	}

	reqLine, err := json.Marshal(blobPullReq{BlobID: blobID})
	if err != nil {
		stream.CancelRead(ErrCodeCancel)
		stream.CancelWrite(ErrCodeCancel)
		return 0, err
	}
	reqLine = append(reqLine, '\n')
	if _, err := stream.Write(reqLine); err != nil {
		stream.CancelRead(ErrCodeCancel)
		return 0, fmt.Errorf("write pull req: %w", err)
	}
	_ = stream.Close() // Half-close write side after sending request.

	f, err := os.OpenFile(destPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		stream.CancelRead(ErrCodeCancel)
		return 0, fmt.Errorf("create dest blob: %w", err)
	}
	defer f.Close()

	// Propagate ctx cancellation directly to QUIC CancelRead so source stops immediately.
	stopCancel := context.AfterFunc(ctx, func() {
		stream.CancelRead(ErrCodeCancel)
	})
	defer stopCancel()

	buf := make([]byte, 32*1024)
	var total int64
	for {
		n, rerr := stream.Read(buf)
		if n > 0 {
			if total+int64(n) > maxBytes {
				stream.CancelRead(ErrCodeTooLarge)
				if onProgress != nil {
					onProgress(PullProgress{WrittenBytes: total, State: BlobAborted})
				}
				return total, fmt.Errorf("blob exceeded max size %d", maxBytes)
			}
			if _, werr := f.Write(buf[:n]); werr != nil {
				stream.CancelRead(ErrCodeCancel)
				if onProgress != nil {
					onProgress(PullProgress{WrittenBytes: total, State: BlobAborted})
				}
				return total, werr
			}
			total += int64(n)
			if onProgress != nil {
				onProgress(PullProgress{WrittenBytes: total, State: BlobFilling})
			}
		}
		if errors.Is(rerr, io.EOF) {
			if expectedLength > 0 && total != expectedLength {
				if onProgress != nil {
					onProgress(PullProgress{WrittenBytes: total, State: BlobAborted})
				}
				return total, fmt.Errorf("blob length mismatch on FIN: got %d, want %d", total, expectedLength)
			}
			if onProgress != nil {
				onProgress(PullProgress{WrittenBytes: total, State: BlobDone})
			}
			return total, nil
		}
		if rerr != nil {
			if onProgress != nil {
				onProgress(PullProgress{WrittenBytes: total, State: BlobAborted})
			}
			var se *quic.StreamError
			if errors.As(rerr, &se) && se.ErrorCode == ErrCodeGone {
				return total, fmt.Errorf("%w: %v", ErrBlobGone, rerr)
			}
			return total, rerr
		}
	}
}
