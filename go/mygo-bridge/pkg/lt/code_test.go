package lt

import (
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestRoomCodeSealResolveAndJamURLOnly(t *testing.T) {
	code, err := GenerateRoomCode()
	if err != nil {
		t.Fatal(err)
	}
	formatted := FormatRoomCode(code)
	if len(formatted) != 7 || formatted[3] != '-' {
		t.Fatalf("unexpected formatted code: %q", formatted)
	}
	norm, ok := NormalizeRoomCode("  " + strings.ToLower(formatted) + " ")
	if !ok || norm != code {
		t.Fatalf("normalize failed: got (%q, %v), want %q", norm, ok, code)
	}
	if _, ok := NormalizeRoomCode("mygo-music://jam/join?r=abc"); ok {
		t.Fatal("URL must not normalize as room code")
	}

	// FormatJoinURL emits mygo-music://jam/join; ParseJoinURL accepts only jam/join (rejects old lt/join).
	sec := []byte("0123456789abcdef")
	peer := strings.Repeat("a", 43)
	jamURL := FormatJoinURL(sec, peer, "https://jam.example.com")
	if !strings.HasPrefix(jamURL, "mygo-music://jam/join?") {
		t.Fatalf("expected jam/join link, got %q", jamURL)
	}
	if _, p, s, err := ParseJoinURL(jamURL); err != nil || p != peer || s != "https://jam.example.com" {
		t.Fatalf("ParseJoinURL(jam) failed: p=%q s=%q err=%v", p, s, err)
	}
	oldURL := strings.Replace(jamURL, "mygo-music://jam/join", "mygo-music://lt/join", 1)
	if _, _, _, err := ParseJoinURL(oldURL); err == nil {
		t.Fatalf("expected ParseJoinURL to reject old lt/join link %q", oldURL)
	}

	// End-to-end sealed POST -> GET -> DELETE against stub server verifying server never sees roomSecret.
	var mu sync.Mutex
	store := map[string][]byte{}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		slot := strings.TrimPrefix(r.URL.Path, "/code/")
		mu.Lock()
		defer mu.Unlock()
		switch r.Method {
		case http.MethodPost:
			var buf bytesBuffer
			_, _ = buf.ReadFrom(r.Body)
			if strings.Contains(buf.String(), "mygo-music://") {
				t.Errorf("server saw plaintext joinURL in /code POST: %s", buf.String())
			}
			store[slot] = buf.Bytes()
			w.WriteHeader(200)
		case http.MethodGet:
			b, ok := store[slot]
			if !ok {
				w.WriteHeader(404)
				return
			}
			_, _ = w.Write(b)
		case http.MethodDelete:
			delete(store, slot)
			w.WriteHeader(200)
		}
	}))
	defer srv.Close()

	ctx := context.Background()
	if err := PublishRoomCode(ctx, srv.Client(), srv.URL, formatted, jamURL); err != nil {
		t.Fatal(err)
	}
	gotURL, err := ResolveRoomCode(ctx, srv.Client(), srv.URL, strings.ToLower(code))
	if err != nil || gotURL != jamURL {
		t.Fatalf("ResolveRoomCode mismatch: got=%q want=%q err=%v", gotURL, jamURL, err)
	}
	DeleteRoomCode(ctx, srv.Client(), srv.URL, code)
	if _, err := ResolveRoomCode(ctx, srv.Client(), srv.URL, code); err == nil {
		t.Fatal("expected 404 after DeleteRoomCode")
	}
}

type bytesBuffer struct{ data []byte }

func (b *bytesBuffer) ReadFrom(r interface{ Read([]byte) (int, error) }) (int64, error) {
	tmp := make([]byte, 512)
	var total int64
	for {
		n, err := r.Read(tmp)
		if n > 0 {
			b.data = append(b.data, tmp[:n]...)
			total += int64(n)
		}
		if err != nil {
			return total, nil
		}
	}
}
func (b *bytesBuffer) Bytes() []byte  { return b.data }
func (b *bytesBuffer) String() string { return string(b.data) }

func TestDefaultInviteLinkIgnoresGuestServerOverride(t *testing.T) {
	sec := []byte("0123456789abcdef")
	peer := strings.Repeat("b", 43)
	link := FormatJoinURL(sec, peer, DefaultSignalURL)
	if strings.Contains(link, "s=") {
		t.Fatalf("default-server invite must omit s=: %q", link)
	}
	_, _, linkServer, err := ParseJoinURL(link)
	if err != nil {
		t.Fatal(err)
	}
	// A guest with a custom server configured still reaches the host on the default server.
	if got := joinSignalURL(linkServer); got != DefaultSignalURL {
		t.Fatalf("default link resolved to %q, want %q", got, DefaultSignalURL)
	}
	custom := FormatJoinURL(sec, peer, "https://jam.example.com/")
	_, _, linkServer, _ = ParseJoinURL(custom)
	if got := joinSignalURL(linkServer); got != "https://jam.example.com" {
		t.Fatalf("custom link resolved to %q", got)
	}
	// Only a short code is looked up on the guest's own server.
	if got := codeSignalURL(" https://jam.example.com "); got != "https://jam.example.com" {
		t.Fatalf("code lookup server = %q", got)
	}
	if got := codeSignalURL(""); got != DefaultSignalURL {
		t.Fatalf("empty override must fall back to default, got %q", got)
	}
}

func TestResolveCodeCommandFailsCleanlyForUnknownCode(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(404) }))
	defer srv.Close()
	m := NewManager()
	if _, err := m.Call("resolve_code", []byte(`{"code":"ABC-DEF","signalUrl":"`+srv.URL+`"}`)); err == nil {
		t.Fatal("expected unknown code to fail")
	}
	if _, err := m.Call("resolve_code", []byte(`{"code":"not a code"}`)); err == nil {
		t.Fatal("expected malformed code to fail")
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.room != nil {
		t.Fatal("resolve_code must never start a room")
	}
}

func TestRoomCodeClearedOnPublishFailureAndBurnedAfterAdmit(t *testing.T) {
	var mu sync.Mutex
	var deleted []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodDelete && strings.HasPrefix(r.URL.Path, "/code/") {
			mu.Lock()
			deleted = append(deleted, r.URL.Path)
			mu.Unlock()
		}
		w.WriteHeader(500)
	}))
	defer srv.Close()

	events := make(chan map[string]any, 16)
	emit := func(ev map[string]any) { events <- ev }
	waitCodeCleared := func(r *RoomSession) {
		t.Helper()
		deadline := time.After(5 * time.Second)
		for {
			select {
			case ev := <-events:
				if ev["type"] == "room.code" && ev["roomCode"] == "" {
					if r.roomCode() != "" {
						t.Fatal("event sent before the code was cleared")
					}
					return
				}
			case <-deadline:
				t.Fatal("room.code clear event never arrived")
			}
		}
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	failing := &RoomSession{IsHost: true, RoomCode: "ABC-DEF", JoinURL: "mygo-music://jam/join?r=x&p=y",
		cfg: RoomConfig{SignalURL: srv.URL}, httpCli: srv.Client(), emit: emit, ctx: ctx}
	failing.publishCodeAsync()
	waitCodeCleared(failing)

	admitted := &RoomSession{IsHost: true, RoomCode: "GHJ-KMN", cfg: RoomConfig{SignalURL: srv.URL}, httpCli: srv.Client(), emit: emit, ctx: ctx}
	admitted.burnCodeAfterAdmit()
	waitCodeCleared(admitted)
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		mu.Lock()
		n := len(deleted)
		mu.Unlock()
		if n == 1 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(deleted) != 1 {
		t.Fatalf("expected one DELETE /code after admission, got %v", deleted)
	}
	slot, _ := CodeSlotAndKey("GHJ-KMN")
	if deleted[0] != "/code/"+slot {
		t.Fatalf("deleted %q, want slot of the burned code", deleted[0])
	}
	// Burning twice is a no-op.
	admitted.burnCodeAfterAdmit()
}
