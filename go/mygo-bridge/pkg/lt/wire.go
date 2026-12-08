package lt

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"sync"
	"time"

	"github.com/quic-go/quic-go"
)

const (
	MaxControlFrameBytes = 256 * 1024
	ClockPingInterval    = 5 * time.Second
	clockWindowSize      = 8
	clockSampleMaxAgeMs  = 60_000
	controlSendQueueCap  = 128
)

// WireMsg is one newline-delimited JSON frame on the ordered QUIC control stream.
type WireMsg struct {
	Type    string          `json:"type"`
	ReqID   string          `json:"reqId,omitempty"`
	Payload json.RawMessage `json:"payload,omitempty"`
}

type clockPingPayload struct {
	T1MonoMs int64 `json:"t1MonoMs"`
}

type clockPongPayload struct {
	T1MonoMs int64 `json:"t1MonoMs"`
	T2MonoMs int64 `json:"t2MonoMs"`
}

// MonotonicClock provides a process-monotonic millisecond counter anchored at startup.
type MonotonicClock struct {
	origin time.Time
}

func NewMonotonicClock() *MonotonicClock {
	return &MonotonicClock{origin: time.Now()}
}

func (c *MonotonicClock) NowMs() int64 {
	return time.Since(c.origin).Milliseconds()
}

type clockSample struct {
	rttMs    int64
	offsetMs int64
	atMonoMs int64
}

// ClockSync estimates guest->host monotonic offset using a sliding min-RTT window
// (immune to wall-clock jumps and JNI jitter). On the host, OffsetMs is always 0.
type ClockSync struct {
	clock  *MonotonicClock
	isHost bool

	mu      sync.RWMutex
	samples []clockSample
	best    clockSample
	hasBest bool
}

func NewClockSync(clock *MonotonicClock, isHost bool) *ClockSync {
	return &ClockSync{
		clock:  clock,
		isHost: isHost,
	}
}

// RecordPong processes a pong reply received at local monotonic time t3MonoMs.
// offset = t2 - (t1 + rtt/2), so hostMonoMs ~= localMonoMs + offset.
func (cs *ClockSync) RecordPong(t1MonoMs, t2MonoMs, t3MonoMs int64) (rttMs, offsetMs int64) {
	if cs.isHost {
		return 0, 0
	}
	rtt := t3MonoMs - t1MonoMs
	if rtt < 0 {
		rtt = 0
	}
	off := t2MonoMs - (t1MonoMs + rtt/2)

	cs.mu.Lock()
	defer cs.mu.Unlock()
	cutoff := t3MonoMs - clockSampleMaxAgeMs
	kept := cs.samples[:0]
	for _, old := range cs.samples {
		if old.atMonoMs >= cutoff {
			kept = append(kept, old)
		}
	}
	kept = append(kept, clockSample{rttMs: rtt, offsetMs: off, atMonoMs: t3MonoMs})
	if len(kept) > clockWindowSize {
		kept = kept[len(kept)-clockWindowSize:]
	}
	cs.samples = kept
	best := cs.samples[0]
	for _, cand := range cs.samples[1:] {
		if cand.rttMs < best.rttMs {
			best = cand
		}
	}
	cs.best = best
	cs.hasBest = true
	return best.rttMs, best.offsetMs
}

// RoomNowMs returns the current estimated host monotonic room clock in milliseconds.
func (cs *ClockSync) RoomNowMs() int64 {
	local := cs.clock.NowMs()
	if cs.isHost {
		return local
	}
	cs.mu.RLock()
	off := cs.best.offsetMs
	cs.mu.RUnlock()
	return local + off
}

// Stats returns the current best-RTT sample (rttMs, offsetMs, calibrated).
func (cs *ClockSync) Stats() (int64, int64, bool) {
	if cs.isHost {
		return 0, 0, true
	}
	cs.mu.RLock()
	defer cs.mu.RUnlock()
	return cs.best.rttMs, cs.best.offsetMs, cs.hasBest
}

type outboundFrame struct {
	raw             []byte
	flushed         chan struct{}
	closeAfterWrite bool
}

// ControlChannel wraps a single ordered bidirectional QUIC control stream for JSON frames.
// Outbound frames are queued onto a bounded channel and flushed by a dedicated writer goroutine
// so callers (including Android main-thread JNI) never block on QUIC flow control.
type ControlChannel struct {
	stream  *quic.Stream
	sendCh  chan outboundFrame
	doneCh  chan struct{}
	closeMu sync.Mutex
	closing bool
	closed  bool
}

func NewControlChannel(stream *quic.Stream) *ControlChannel {
	c := &ControlChannel{
		stream: stream,
		sendCh: make(chan outboundFrame, controlSendQueueCap),
		doneCh: make(chan struct{}),
	}
	go c.writeLoop()
	return c
}

func (c *ControlChannel) writeLoop() {
	for {
		select {
		case f := <-c.sendCh:
			_ = c.stream.SetWriteDeadline(time.Now().Add(10 * time.Second))
			_, err := c.stream.Write(f.raw)
			_ = c.stream.SetWriteDeadline(time.Time{})
			if f.closeAfterWrite {
				_ = c.stream.Close()
				if f.flushed != nil {
					close(f.flushed)
				}
				return
			}
			if f.flushed != nil {
				close(f.flushed)
			}
			if err != nil {
				c.Close()
				return
			}
		case <-c.doneCh:
			return
		}
	}
}

// Close stops the writer goroutine and cancels pending stream writes.
func (c *ControlChannel) Close() {
	c.closeMu.Lock()
	if c.closed {
		c.closeMu.Unlock()
		return
	}
	wasClosing := c.closing
	c.closed = true
	c.closing = true
	close(c.doneCh)
	c.closeMu.Unlock()
	if !wasClosing {
		c.stream.CancelWrite(ErrCodeCancel)
	}
}

func encodeWireFrame(msg WireMsg) ([]byte, error) {
	raw, err := json.Marshal(msg)
	if err != nil {
		return nil, err
	}
	if len(raw) > MaxControlFrameBytes {
		return nil, fmt.Errorf("control frame exceeds %d bytes (%d)", MaxControlFrameBytes, len(raw))
	}
	return append(raw, '\n'), nil
}

// Send enqueues one newline-delimited JSON WireMsg without blocking on network backpressure.
func (c *ControlChannel) Send(msg WireMsg) error {
	raw, err := encodeWireFrame(msg)
	if err != nil {
		return err
	}
	c.closeMu.Lock()
	if c.closed || c.closing {
		c.closeMu.Unlock()
		return errors.New("control channel closed")
	}
	select {
	case c.sendCh <- outboundFrame{raw: raw}:
		c.closeMu.Unlock()
		return nil
	default:
		c.closeMu.Unlock()
		c.Close()
		return errors.New("control send queue overflow")
	}
}

// SendAndCloseBestEffort enqueues msg as the final frame on the single writer goroutine, cleanly
// closes the stream (FIN, never RESET), and waits briefly for wire delivery before QUIC teardown.
func (c *ControlChannel) SendAndCloseBestEffort(msg WireMsg, timeout time.Duration) {
	raw, err := encodeWireFrame(msg)
	if err != nil {
		c.Close()
		return
	}
	flushed := make(chan struct{})
	c.closeMu.Lock()
	if c.closed || c.closing {
		c.closeMu.Unlock()
		return
	}
	c.closing = true
	queued := false
	select {
	case c.sendCh <- outboundFrame{raw: raw, flushed: flushed, closeAfterWrite: true}:
		queued = true
	default:
	}
	c.closeMu.Unlock()
	if queued {
		select {
		case <-flushed:
			wait := timeout
			if wait > 150*time.Millisecond {
				wait = 150 * time.Millisecond
			}
			time.Sleep(wait)
		case <-time.After(timeout):
		}
	}
	c.Close()
}

// ReadLoop reads bounded JSON frames until EOF, stream error, or ctx cancellation.
func (c *ControlChannel) ReadLoop(ctx context.Context, onMsg func(WireMsg)) error {
	stopCancel := context.AfterFunc(ctx, func() {
		c.stream.CancelRead(ErrCodeCancel)
	})
	defer stopCancel()

	br := bufio.NewReaderSize(c.stream, 16*1024)
	for {
		line, err := readBoundedLine(br, MaxControlFrameBytes)
		if err != nil {
			if errors.Is(err, io.EOF) || ctx.Err() != nil {
				return err
			}
			return fmt.Errorf("read control frame: %w", err)
		}
		if len(line) == 0 {
			continue
		}
		var msg WireMsg
		if uerr := json.Unmarshal(line, &msg); uerr != nil {
			return fmt.Errorf("decode control frame: %w", uerr)
		}
		onMsg(msg)
	}
}

func readBoundedLine(br *bufio.Reader, maxBytes int) ([]byte, error) {
	var out []byte
	for {
		frag, isPrefix, err := br.ReadLine()
		if err != nil {
			return nil, err
		}
		if len(out)+len(frag) > maxBytes {
			return nil, fmt.Errorf("control line exceeded %d bytes", maxBytes)
		}
		out = append(out, frag...)
		if !isPrefix {
			return out, nil
		}
	}
}
