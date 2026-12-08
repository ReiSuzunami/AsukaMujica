package lt

import (
	"crypto"
	"crypto/ed25519"
	"crypto/hmac"
	"crypto/mldsa"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"errors"
	"fmt"
	"math/big"
	"time"
)

const (
	AlgMLDSA44 = "mldsa44"
	AlgEd25519 = "ed25519"

	ALPNProto = "asuka-lt/1"

	admitLabel = "lt-admit-v1"
)

// Identity holds an ephemeral or persisted peer keypair and its self-signed TLS certificate.
type Identity struct {
	Alg     string
	PeerID  string
	RawPub  []byte
	CertDER []byte
	TLSCert tls.Certificate
}

// PeerID computes the canonical algorithm-tagged 32-byte peer identifier:
// base64url_nopad(SHA-256("lt-v1:" || alg || ":" || rawPubKey)).
func PeerID(alg string, rawPub []byte) string {
	h := sha256.New()
	h.Write([]byte("lt-v1:"))
	h.Write([]byte(alg))
	h.Write([]byte(":"))
	h.Write(rawPub)
	return base64.RawURLEncoding.EncodeToString(h.Sum(nil))
}

// RoomSlot computes the untrusted signaling slot key:
// base64url_nopad(SHA-256("lt-slot:" || roomSecret)).
func RoomSlot(roomSecret []byte) string {
	h := sha256.New()
	h.Write([]byte("lt-slot:"))
	h.Write(roomSecret)
	return base64.RawURLEncoding.EncodeToString(h.Sum(nil))
}

// MailboxSlot computes the untrusted foreground invite mailbox key:
// base64url_nopad(SHA-256("lt-mailbox-v1:" || peerID)).
func MailboxSlot(peerID string) string {
	h := sha256.New()
	h.Write([]byte("lt-mailbox-v1:"))
	h.Write([]byte(peerID))
	return base64.RawURLEncoding.EncodeToString(h.Sum(nil))
}

// AdmissionMAC computes HMAC-SHA256(roomSecret, ExportKeyingMaterial("lt-admit-v1", nil, 32)).
func AdmissionMAC(roomSecret []byte, cs tls.ConnectionState) ([]byte, error) {
	ekm, err := cs.ExportKeyingMaterial(admitLabel, nil, 32)
	if err != nil {
		return nil, fmt.Errorf("export keying material: %w", err)
	}
	mac := hmac.New(sha256.New, roomSecret)
	mac.Write(ekm)
	return mac.Sum(nil), nil
}

// VerifyAdmissionMAC checks the peer's channel-bound admission proof in constant time.
func VerifyAdmissionMAC(roomSecret []byte, cs tls.ConnectionState, got []byte) bool {
	want, err := AdmissionMAC(roomSecret, cs)
	if err != nil {
		return false
	}
	return hmac.Equal(want, got)
}

// GenerateIdentity creates a new ephemeral peer identity for the requested algorithm
// ("mldsa44" or "ed25519") along with a self-signed X.509 leaf certificate.
func GenerateIdentity(alg string) (*Identity, error) {
	return GenerateIdentityFromSeed(alg, nil)
}

// GenerateIdentityFromSeed derives a deterministic peer identity from a 32-byte seed when provided
// (Phase 2 accountless persistent identity), or generates a fresh ephemeral identity if seed is nil.
func GenerateIdentityFromSeed(alg string, seed []byte) (*Identity, error) {
	if len(seed) != 0 && len(seed) != 32 {
		return nil, fmt.Errorf("identity seed must be 32 bytes, got %d", len(seed))
	}
	var (
		priv   crypto.Signer
		pub    crypto.PublicKey
		rawPub []byte
	)
	switch alg {
	case AlgMLDSA44:
		var (
			sk  *mldsa.PrivateKey
			err error
		)
		if len(seed) == 32 {
			sk, err = mldsa.NewPrivateKey(mldsa.MLDSA44(), seed)
		} else {
			sk, err = mldsa.GenerateKey(mldsa.MLDSA44())
		}
		if err != nil {
			return nil, fmt.Errorf("generate mldsa44 key: %w", err)
		}
		priv = sk
		pub = sk.PublicKey()
		rawPub = sk.PublicKey().Bytes()
	case AlgEd25519:
		if len(seed) == 32 {
			sk := ed25519.NewKeyFromSeed(seed)
			pk := sk.Public().(ed25519.PublicKey)
			priv, pub, rawPub = sk, pk, []byte(pk)
		} else {
			pk, sk, err := ed25519.GenerateKey(rand.Reader)
			if err != nil {
				return nil, fmt.Errorf("generate ed25519 key: %w", err)
			}
			priv, pub, rawPub = sk, pk, []byte(pk)
		}
	default:
		return nil, fmt.Errorf("unsupported identity algorithm %q", alg)
	}

	peerID := PeerID(alg, rawPub)
	serialBytes := make([]byte, 16)
	if _, err := rand.Read(serialBytes); err != nil {
		return nil, fmt.Errorf("serial rand: %w", err)
	}
	serial := new(big.Int).SetBytes(serialBytes)
	if serial.Sign() == 0 {
		serial.SetInt64(1)
	}

	now := time.Now().UTC()
	tmpl := &x509.Certificate{
		SerialNumber: serial,
		Subject:      pkix.Name{CommonName: peerID},
		NotBefore:    now.Add(-5 * time.Minute),
		NotAfter:     now.Add(24 * time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth, x509.ExtKeyUsageClientAuth},
	}

	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, pub, priv)
	if err != nil {
		return nil, fmt.Errorf("create self-signed cert (%s): %w", alg, err)
	}
	leaf, err := x509.ParseCertificate(der)
	if err != nil {
		return nil, fmt.Errorf("parse self-signed cert: %w", err)
	}

	return &Identity{
		Alg:     alg,
		PeerID:  peerID,
		RawPub:  rawPub,
		CertDER: der,
		TLSCert: tls.Certificate{
			Certificate: [][]byte{der},
			PrivateKey:  priv,
			Leaf:        leaf,
		},
	}, nil
}

// PeerIDFromCert derives the canonical peerId from a peer's X.509 leaf certificate.
func PeerIDFromCert(cert *x509.Certificate) (string, string, error) {
	if cert == nil {
		return "", "", errors.New("nil peer certificate")
	}
	switch pk := cert.PublicKey.(type) {
	case *mldsa.PublicKey:
		switch pk.Parameters() {
		case mldsa.MLDSA44():
			return PeerID(AlgMLDSA44, pk.Bytes()), AlgMLDSA44, nil
		default:
			return "", "", fmt.Errorf("unsupported mldsa parameter set: %v", pk.Parameters())
		}
	case ed25519.PublicKey:
		return PeerID(AlgEd25519, []byte(pk)), AlgEd25519, nil
	default:
		return "", "", fmt.Errorf("unsupported peer public key type %T", cert.PublicKey)
	}
}

func verifyPeerConnection(cs tls.ConnectionState, expectedPeerID string, requirePin bool) error {
	if len(cs.PeerCertificates) == 0 {
		return errors.New("peer presented no certificate")
	}
	peerID, _, err := PeerIDFromCert(cs.PeerCertificates[0])
	if err != nil {
		return err
	}
	if requirePin && expectedPeerID == "" {
		return errors.New("missing required host peerId pin")
	}
	if expectedPeerID != "" && peerID != expectedPeerID {
		return fmt.Errorf("peerId mismatch: got %s, want %s", peerID, expectedPeerID)
	}
	return nil
}

// ServerTLSConfig returns a PQC mTLS 1.3 server config locked to X25519MLKEM768
// with session tickets disabled.
func ServerTLSConfig(id *Identity) *tls.Config {
	return &tls.Config{
		MinVersion:             tls.VersionTLS13,
		CurvePreferences:       []tls.CurveID{tls.X25519MLKEM768},
		SessionTicketsDisabled: true,
		NextProtos:             []string{ALPNProto},
		Certificates:           []tls.Certificate{id.TLSCert},
		ClientAuth:             tls.RequireAnyClientCert,
		VerifyConnection: func(cs tls.ConnectionState) error {
			return verifyPeerConnection(cs, "", false)
		},
	}
}

// ClientTLSConfig returns a PQC mTLS 1.3 client config locked to X25519MLKEM768
// that strictly pins non-empty expectedHostPeerID inside VerifyConnection.
func ClientTLSConfig(id *Identity, expectedHostPeerID string) *tls.Config {
	return &tls.Config{
		MinVersion:             tls.VersionTLS13,
		CurvePreferences:       []tls.CurveID{tls.X25519MLKEM768},
		SessionTicketsDisabled: true,
		NextProtos:             []string{ALPNProto},
		Certificates:           []tls.Certificate{id.TLSCert},
		InsecureSkipVerify:     true, // Self-signed cert verified strictly by PeerID pinning below.
		VerifyConnection: func(cs tls.ConnectionState) error {
			return verifyPeerConnection(cs, expectedHostPeerID, true)
		},
	}
}
