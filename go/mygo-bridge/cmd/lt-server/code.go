package main

import (
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"
)

const (
	maxCodeSlots    = 4096
	maxCodeBodySize = 2 * 1024
	codeSlotTTL     = 15 * time.Minute
)

type codeEntry struct {
	body      []byte
	updatedAt time.Time
}

func isValidCodeSlot(s string) bool {
	if len(s) < 16 || len(s) > 80 {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		if !((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
			return false
		}
	}
	return true
}

func mountCodeHandler(mux *http.ServeMux, trustProxyHeader string) {
	var mu sync.Mutex
	entries := make(map[string]codeEntry)
	limiter := newIPRateLimiter(60)

	mux.HandleFunc("/code/", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		slot := strings.TrimPrefix(r.URL.Path, "/code/")
		if !isValidCodeSlot(slot) {
			http.Error(w, "invalid slot", http.StatusBadRequest)
			return
		}
		now := time.Now()
		if !limiter.allow(clientIPFromRequest(r, trustProxyHeader), now) {
			http.Error(w, "rate limited", http.StatusTooManyRequests)
			return
		}
		// Read and validate a POST body before taking the lock; the lock only guards the map,
		// and responses are written after it is released.
		var raw []byte
		switch r.Method {
		case http.MethodPost:
			body, err := io.ReadAll(io.LimitReader(r.Body, maxCodeBodySize+1))
			if err != nil || len(body) == 0 || len(body) > maxCodeBodySize {
				http.Error(w, "invalid body size", http.StatusBadRequest)
				return
			}
			var obj map[string]any
			if json.Unmarshal(body, &obj) != nil || len(obj) == 0 {
				http.Error(w, "invalid json object", http.StatusBadRequest)
				return
			}
			raw = body
		case http.MethodGet, http.MethodDelete:
		default:
			http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
			return
		}

		status, out := http.StatusOK, []byte(`{"ok":true}`)
		mu.Lock()
		for k, e := range entries {
			if now.Sub(e.updatedAt) > codeSlotTTL {
				delete(entries, k)
			}
		}
		switch r.Method {
		case http.MethodPost:
			// Expired entries were swept above, so any entry left is live: first writer keeps the slot.
			if _, exists := entries[slot]; exists {
				status = http.StatusConflict
			} else if len(entries) >= maxCodeSlots {
				status = http.StatusServiceUnavailable
			} else {
				entries[slot] = codeEntry{body: raw, updatedAt: now}
			}
		case http.MethodGet:
			if e, ok := entries[slot]; ok {
				out = e.body
			} else {
				status = http.StatusNotFound
			}
		case http.MethodDelete:
			delete(entries, slot)
		}
		mu.Unlock()

		switch status {
		case http.StatusConflict:
			http.Error(w, "slot taken", status)
		case http.StatusServiceUnavailable:
			http.Error(w, "capacity reached", status)
		case http.StatusNotFound:
			http.Error(w, "not found", status)
		default:
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write(out)
		}
	})
}
