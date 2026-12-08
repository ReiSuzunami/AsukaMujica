package main

import (
	"encoding/json"
	"io"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	mailboxTTL           = 5 * time.Minute
	maxMailboxes         = 4096
	maxInvitesPerMailbox = 4
	maxMailboxBodyBytes  = 8 * 1024
	mailboxRatePerMin    = 12
)

type mailboxEntry struct {
	seq     int64
	invites []json.RawMessage
	updated time.Time
	notify  chan struct{}
}

type mailboxHub struct {
	mu      sync.Mutex
	boxes   map[string]*mailboxEntry
	waiters map[string]*waiterEntry
	ttl     time.Duration
	maxBox  int
	seqGen  atomic.Int64
}

func newMailboxHub(ttl time.Duration, maxBox int) *mailboxHub {
	if ttl <= 0 {
		ttl = mailboxTTL
	}
	if maxBox <= 0 {
		maxBox = maxMailboxes
	}
	h := &mailboxHub{
		boxes:   make(map[string]*mailboxEntry),
		waiters: make(map[string]*waiterEntry),
		ttl:     ttl,
		maxBox:  maxBox,
	}
	h.seqGen.Store(time.Now().UnixMicro())
	return h
}

func (h *mailboxHub) sweepLocked(now time.Time) {
	for k, mb := range h.boxes {
		if now.Sub(mb.updated) > h.ttl {
			delete(h.boxes, k)
		}
	}
}

func (h *mailboxHub) startSweeper(stop <-chan struct{}) {
	tk := time.NewTicker(time.Minute)
	defer tk.Stop()
	for {
		select {
		case <-tk.C:
			h.mu.Lock()
			h.sweepLocked(time.Now())
			h.mu.Unlock()
		case <-stop:
			return
		}
	}
}

func (h *mailboxHub) post(key string, raw []byte) (int64, bool) {
	now := time.Now()
	h.mu.Lock()
	defer h.mu.Unlock()
	mb, ok := h.boxes[key]
	if !ok {
		if len(h.boxes) >= h.maxBox {
			h.sweepLocked(now)
			if len(h.boxes) >= h.maxBox {
				return 0, false
			}
		}
		mb = &mailboxEntry{updated: now, notify: make(chan struct{})}
		h.boxes[key] = mb
	}
	mb.seq = h.seqGen.Add(1)
	copied := append([]byte(nil), raw...)
	mb.invites = append(mb.invites, json.RawMessage(copied))
	if len(mb.invites) > maxInvitesPerMailbox {
		mb.invites = mb.invites[len(mb.invites)-maxInvitesPerMailbox:]
	}
	mb.updated = now
	close(mb.notify)
	mb.notify = make(chan struct{})
	if w, wok := h.waiters[key]; wok {
		close(w.ch)
		delete(h.waiters, key)
	}
	return mb.seq, true
}

func (h *mailboxHub) wait(done <-chan struct{}, key string, afterSeq int64, timeout time.Duration) ([]json.RawMessage, int64, bool) {
	if afterSeq < 0 {
		afterSeq = 0
	}
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	for {
		h.mu.Lock()
		mb, ok := h.boxes[key]
		if ok {
			seq := mb.seq
			invs := append([]json.RawMessage(nil), mb.invites...)
			ch := mb.notify
			h.mu.Unlock()
			if seq != afterSeq && len(invs) > 0 {
				return invs, seq, true
			}
			select {
			case <-ch:
			case <-done:
				return nil, 0, false
			case <-timer.C:
				return nil, 0, false
			}
			continue
		}
		w, wok := h.waiters[key]
		if !wok {
			if len(h.waiters) >= maxSlotWaiters {
				h.mu.Unlock()
				return nil, 0, false
			}
			w = &waiterEntry{ch: make(chan struct{})}
			h.waiters[key] = w
		}
		w.count++
		ch := w.ch
		h.mu.Unlock()
		release := func() {
			h.mu.Lock()
			if cur, exists := h.waiters[key]; exists && cur == w {
				cur.count--
				if cur.count <= 0 {
					delete(h.waiters, key)
				}
			}
			h.mu.Unlock()
		}
		select {
		case <-ch:
			release()
		case <-done:
			release()
			return nil, 0, false
		case <-timer.C:
			release()
			return nil, 0, false
		}
	}
}

func mountMailboxHandler(mux *http.ServeMux, mbHub *mailboxHub, pollWait time.Duration, trustProxyHeader string) {
	limiter := newIPRateLimiter(mailboxRatePerMin)
	mux.HandleFunc("/mailbox/", func(w http.ResponseWriter, r *http.Request) {
		key := strings.TrimPrefix(r.URL.Path, "/mailbox/")
		if len(key) != 43 || strings.Contains(key, "/") {
			http.Error(w, "bad mailbox key", http.StatusBadRequest)
			return
		}
		switch r.Method {
		case http.MethodPost:
			ip := clientIPFromRequest(r, trustProxyHeader)
			if !limiter.allow(ip, time.Now()) {
				http.Error(w, "rate limited", http.StatusTooManyRequests)
				return
			}
			body, err := io.ReadAll(io.LimitReader(r.Body, maxMailboxBodyBytes+1))
			if err != nil || len(body) == 0 || len(body) > maxMailboxBodyBytes {
				http.Error(w, "bad body", http.StatusBadRequest)
				return
			}
			// Require a JSON object (reject primitive poison payloads like 1 or "x").
			var obj map[string]json.RawMessage
			if json.Unmarshal(body, &obj) != nil || len(obj) == 0 {
				http.Error(w, "bad body", http.StatusBadRequest)
				return
			}
			seq, ok := mbHub.post(key, body)
			if !ok {
				http.Error(w, "capacity exceeded", http.StatusServiceUnavailable)
				return
			}
			w.Header().Set("Content-Type", "application/json")
			w.Header().Set("X-LT-Seq", strconv.FormatInt(seq, 10))
			_ = json.NewEncoder(w).Encode(map[string]any{"seq": seq})
		case http.MethodGet:
			afterSeq, _ := strconv.ParseInt(r.URL.Query().Get("after"), 10, 64)
			invs, seq, ok := mbHub.wait(r.Context().Done(), key, afterSeq, pollWait)
			if !ok {
				if r.Context().Err() != nil {
					return
				}
				http.Error(w, "timeout", http.StatusRequestTimeout)
				return
			}
			w.Header().Set("Content-Type", "application/json")
			w.Header().Set("X-LT-Seq", strconv.FormatInt(seq, 10))
			_ = json.NewEncoder(w).Encode(map[string]any{"seq": seq, "invites": invs})
		default:
			http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		}
	})
}
