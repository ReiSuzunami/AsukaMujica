package lt

import (
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/quic-go/quic-go"
)

func TestClassifyConnErrBuckets(t *testing.T) {
	cases := map[error]string{
		nil:           "",
		errOfferRenew: "",
		errQuietRetry: "",
		tagConnErr(ReasonSignalUnreachable, errors.New("dial tcp: lookup jam.example: no such host")): ReasonSignalUnreachable,
		tagConnErr(ReasonP2PLimited, errors.New("ice: timeout")):                                      ReasonP2PLimited,
		tagConnErr(ReasonNetwork, errors.New("no interfaces")):                                        ReasonNetwork,
		fmt.Errorf("wrapped: %w", tagConnErr(ReasonRejected, errors.New("admission rejected: x"))):    ReasonRejected,
		errors.New("untagged"): ReasonSignalUnreachable,
	}
	for err, want := range cases {
		if got := classifyConnErr(err); got != want {
			t.Errorf("classifyConnErr(%v) = %q, want %q", err, got, want)
		}
	}
	if tagConnErr(ReasonP2PLimited, nil) != nil {
		t.Fatal("tagging nil must stay nil")
	}
}

func TestAdmissionRejectionAndForeignGuestDetection(t *testing.T) {
	full := fmt.Errorf("decode admit resp: %w", &quic.ApplicationError{Remote: true, ErrorCode: 0x107})
	if !isAdmissionRejection(full) || !isAdmissionRejection(errors.New("admission rejected: unauthorized")) {
		t.Fatal("room full / unauthorized must read as rejected")
	}
	if isAdmissionRejection(&quic.ApplicationError{Remote: false, ErrorCode: 0x107}) || isAdmissionRejection(errors.New("timeout")) {
		t.Fatal("local closes and timeouts are not rejections")
	}
	if !isForeignGuest(errors.New("guest slot already bound to peer a (got b)")) || isForeignGuest(errors.New("quic accept: timeout")) {
		t.Fatal("foreign guest detection mismatch")
	}
}

func TestRoomLoopReportsBucketsAndSignalRecovery(t *testing.T) {
	var healthy atomic.Bool
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case strings.HasPrefix(r.URL.Path, "/slot/") && !healthy.Load():
			w.WriteHeader(http.StatusInternalServerError)
		case strings.HasSuffix(r.URL.Path, "/offer") && r.Method == http.MethodPost:
			w.Header().Set("X-LT-Seq", "1")
			w.WriteHeader(http.StatusOK)
		case strings.HasSuffix(r.URL.Path, "/answer"):
			w.WriteHeader(http.StatusRequestTimeout) // long-poll: nobody joined yet
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	events := make(chan map[string]any, 256)
	m := NewManager()
	m.SetEventCallback(func(ev map[string]any) { events <- ev })
	if _, err := m.Call("create_room", []byte(`{"cacheDir":"`+t.TempDir()+`","signalUrl":"`+srv.URL+`"}`)); err != nil {
		t.Fatal(err)
	}
	defer func() { _, _ = m.Call("leave_room", []byte(`{}`)) }()

	wait := func(match func(map[string]any) bool) map[string]any {
		t.Helper()
		deadline := time.After(10 * time.Second)
		for {
			select {
			case ev := <-events:
				if match(ev) {
					return ev
				}
			case <-deadline:
				t.Fatal("expected event never arrived")
			}
		}
	}
	for streak := 1; streak <= 2; streak++ {
		ev := wait(func(ev map[string]any) bool { return ev["type"] == "room.reconnecting" })
		if ev["reason"] != ReasonSignalUnreachable || ev["failStreak"] != streak {
			t.Fatalf("unexpected reconnecting event: %v", ev)
		}
		if _, leaked := ev["error"]; leaked {
			t.Fatalf("raw error must not cross to the UI: %v", ev)
		}
	}
	healthy.Store(true)
	wait(func(ev map[string]any) bool { return ev["type"] == "room.waiting" })
}
