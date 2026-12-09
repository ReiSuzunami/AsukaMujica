package lt

import (
	"errors"
	"strings"

	"github.com/quic-go/quic-go"
)

// Connection failure buckets reported to the UI in room.reconnecting {reason, failStreak}.
// The raw error string never leaves Go: it can carry server URLs or peer details.
const (
	ReasonSignalUnreachable = "signal_unreachable" // DNS / TLS / HTTP failure talking to the signal server
	ReasonP2PLimited        = "p2p_limited"        // signaling works, the direct/relayed path does not
	ReasonRejected          = "rejected"           // the host refused us: room full or invite no longer valid
	ReasonNetwork           = "network"            // this device has no usable network interface
)

// errOfferRenew ends an attempt whose offer aged out with nobody joining: not a failure, the
// loop simply posts a fresh offer.
var errOfferRenew = errors.New("offer renewed")

// errQuietRetry ends a host attempt that a foreign or duplicate guest caused (wrong secret, seat
// taken): the host keeps waiting for its own guest without showing an error.
var errQuietRetry = errors.New("foreign guest refused")

type connErr struct {
	reason string
	err    error
}

func (e *connErr) Error() string { return e.err.Error() }
func (e *connErr) Unwrap() error { return e.err }

// tagConnErr marks err with the bucket it belongs to (nil stays nil).
func tagConnErr(reason string, err error) error {
	if err == nil {
		return nil
	}
	return &connErr{reason: reason, err: err}
}

// classifyConnErr maps an establishOnce error to its bucket; "" means retry without reporting.
func classifyConnErr(err error) string {
	if err == nil || errors.Is(err, errOfferRenew) || errors.Is(err, errQuietRetry) {
		return ""
	}
	var ce *connErr
	if errors.As(err, &ce) {
		return ce.reason
	}
	return ReasonSignalUnreachable
}

// Host-side QUIC close codes (conn.go) that mean the guest was turned away.
var rejectCloseCodes = map[quic.ApplicationErrorCode]bool{0x101: true, 0x102: true, 0x105: true, 0x107: true}

// isAdmissionRejection reports whether a guest-side handshake error means the host refused us.
func isAdmissionRejection(err error) bool {
	if err == nil {
		return false
	}
	var appErr *quic.ApplicationError
	if errors.As(err, &appErr) && appErr.Remote && rejectCloseCodes[appErr.ErrorCode] {
		return true
	}
	return strings.Contains(err.Error(), "admission rejected")
}

// isForeignGuest reports whether a host-side accept error came from a guest that is not ours.
func isForeignGuest(err error) bool {
	if err == nil {
		return false
	}
	msg := err.Error()
	return strings.Contains(msg, "slot already bound") || strings.Contains(msg, "admission verification failed") ||
		strings.Contains(msg, "missing certificate") || strings.Contains(msg, "decode admit frame")
}
