package lt

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"
	"time"

	"github.com/pion/ice/v4"
	"github.com/pion/transport/v5"
	"github.com/quic-go/quic-go"
	"github.com/wlynxg/anet"
)

var fixedICEPeerAddr = &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 1}

// icePacketConn adapts a message-oriented *ice.Conn (net.Conn) to net.PacketConn
// so quic-go can run directly over a negotiated ICE candidate pair.
// It returns a stable synthetic peer address so ICE pair updates never trigger
// spurious QUIC path validation or nil-addr dereferences.
type icePacketConn struct {
	conn *ice.Conn
}

func newICEPacketConn(conn *ice.Conn) net.PacketConn {
	return &icePacketConn{conn: conn}
}

func (p *icePacketConn) ReadFrom(b []byte) (int, net.Addr, error) {
	n, err := p.conn.Read(b)
	return n, fixedICEPeerAddr, err
}

func (p *icePacketConn) WriteTo(b []byte, _ net.Addr) (int, error) {
	return p.conn.Write(b)
}

func (p *icePacketConn) Close() error                       { return p.conn.Close() }
func (p *icePacketConn) LocalAddr() net.Addr                { return p.conn.LocalAddr() }
func (p *icePacketConn) SetDeadline(t time.Time) error      { return p.conn.SetDeadline(t) }
func (p *icePacketConn) SetReadDeadline(t time.Time) error  { return p.conn.SetReadDeadline(t) }
func (p *icePacketConn) SetWriteDeadline(t time.Time) error { return p.conn.SetWriteDeadline(t) }

// DefaultQUICConfig returns the baseline QUIC parameters for Listen Together.
func DefaultQUICConfig() *quic.Config {
	return &quic.Config{
		HandshakeIdleTimeout: 10 * time.Second,
		MaxIdleTimeout:       30 * time.Second,
		KeepAlivePeriod:      10 * time.Second,
		MaxIncomingStreams:   32,
	}
}

type admitFrame struct {
	Kind string `json:"kind,omitempty"`
	MAC  string `json:"mac,omitempty"`
}

type admitResp struct {
	OK    bool   `json:"ok"`
	Error string `json:"error,omitempty"`
}

// PeerSession wraps an admitted QUIC connection and its underlying transport/ICE resources.
type PeerSession struct {
	Conn       *quic.Conn
	RemotePeer string
	Transport  *quic.Transport
	Listener   *quic.Listener
	ICEConn    *ice.Conn
	Agent      *ice.Agent
	closeOnce  sync.Once
}

// Close releases QUIC, transport, ICE connection, and agent resources.
func (s *PeerSession) Close() error {
	var firstErr error
	s.closeOnce.Do(func() {
		if s.Conn != nil {
			_ = s.Conn.CloseWithError(0, "session closed")
		}
		if s.Listener != nil {
			_ = s.Listener.Close()
		}
		if s.Transport != nil {
			_ = s.Transport.Close()
		}
		if s.ICEConn != nil {
			_ = s.ICEConn.Close()
		}
		if s.Agent != nil {
			firstErr = s.Agent.Close()
		}
	})
	return firstErr
}

// AcceptQUICOverICE accepts a single PQC mTLS QUIC connection over an established
// ICE connection and verifies the guest's channel-bound roomSecret admission MAC.
// If allowedGuestPeerID is non-empty, only that peerId may re-admit (e.g. after reconnect).
func AcceptQUICOverICE(
	ctx context.Context,
	agent *ice.Agent,
	iceConn *ice.Conn,
	id *Identity,
	roomSecret []byte,
	allowedGuestPeerID ...string,
) (*PeerSession, error) {
	var pinnedGuest string
	if len(allowedGuestPeerID) > 0 {
		pinnedGuest = allowedGuestPeerID[0]
	}
	return AcceptQUICOverICEWithInvites(ctx, agent, iceConn, id, roomSecret, pinnedGuest, nil)
}

// AcceptQUICOverICEWithInvites accepts a PQC mTLS QUIC connection and admits the guest via either
// channel-bound roomSecret HMAC (QR/link) or mTLS peerId membership in invitedGuests (Phase 2 friend invite).
func AcceptQUICOverICEWithInvites(
	ctx context.Context,
	agent *ice.Agent,
	iceConn *ice.Conn,
	id *Identity,
	roomSecret []byte,
	pinnedGuest string,
	invitedGuests map[string]bool,
) (*PeerSession, error) {
	tr := &quic.Transport{Conn: newICEPacketConn(iceConn)}
	ln, err := tr.Listen(ServerTLSConfig(id), DefaultQUICConfig())
	if err != nil {
		_ = tr.Close()
		return nil, fmt.Errorf("quic listen: %w", err)
	}

	conn, err := ln.Accept(ctx)
	if err != nil {
		_ = ln.Close()
		_ = tr.Close()
		return nil, fmt.Errorf("quic accept: %w", err)
	}

	cs := conn.ConnectionState().TLS
	if len(cs.PeerCertificates) == 0 {
		_ = conn.CloseWithError(0x101, "missing cert")
		_ = ln.Close()
		_ = tr.Close()
		return nil, errors.New("guest missing certificate")
	}
	guestPeerID, _, err := PeerIDFromCert(cs.PeerCertificates[0])
	if err != nil {
		_ = conn.CloseWithError(0x102, "invalid cert")
		_ = ln.Close()
		_ = tr.Close()
		return nil, err
	}
	if pinnedGuest != "" && guestPeerID != pinnedGuest {
		_ = conn.CloseWithError(0x107, "room full")
		_ = ln.Close()
		_ = tr.Close()
		return nil, fmt.Errorf("guest slot already bound to peer %s (got %s)", pinnedGuest, guestPeerID)
	}

	admitCtx, admitCancel := context.WithTimeout(ctx, 5*time.Second)
	defer admitCancel()
	admitStream, err := conn.AcceptStream(admitCtx)
	if err != nil {
		_ = conn.CloseWithError(0x103, "no admit stream")
		_ = ln.Close()
		_ = tr.Close()
		return nil, fmt.Errorf("accept admit stream: %w", err)
	}
	_ = admitStream.SetDeadline(time.Now().Add(5 * time.Second))

	var frame admitFrame
	if err := json.NewDecoder(io.LimitReader(admitStream, 4096)).Decode(&frame); err != nil {
		_ = admitStream.Close()
		_ = conn.CloseWithError(0x104, "bad admit frame")
		_ = ln.Close()
		_ = tr.Close()
		return nil, fmt.Errorf("decode admit frame: %w", err)
	}
	admitted := false
	if frame.Kind == "friend" {
		// TLS 1.3 ML-DSA-44 CertificateVerify already proved ownership of guestPeerID's private key.
		admitted = invitedGuests != nil && invitedGuests[guestPeerID]
	} else if len(roomSecret) > 0 {
		gotMAC, decErr := base64.RawURLEncoding.DecodeString(frame.MAC)
		admitted = decErr == nil && VerifyAdmissionMAC(roomSecret, cs, gotMAC)
	}
	if !admitted {
		_ = json.NewEncoder(admitStream).Encode(admitResp{OK: false, Error: "unauthorized"})
		_ = admitStream.Close()
		_ = conn.CloseWithError(0x105, "unauthorized")
		_ = ln.Close()
		_ = tr.Close()
		return nil, errors.New("admission verification failed")
	}
	if err := json.NewEncoder(admitStream).Encode(admitResp{OK: true}); err != nil {
		_ = admitStream.Close()
		_ = conn.CloseWithError(0x106, "admit ack failed")
		_ = ln.Close()
		_ = tr.Close()
		return nil, fmt.Errorf("encode admit resp: %w", err)
	}
	_ = admitStream.Close()

	return &PeerSession{
		Conn:       conn,
		RemotePeer: guestPeerID,
		Transport:  tr,
		Listener:   ln,
		ICEConn:    iceConn,
		Agent:      agent,
	}, nil
}

// DialQUICOverICE dials a PQC mTLS QUIC connection over an established ICE connection,
// pinning expectedHostPeerID and proving roomSecret inside the TLS channel.
func DialQUICOverICE(
	ctx context.Context,
	agent *ice.Agent,
	iceConn *ice.Conn,
	id *Identity,
	expectedHostPeerID string,
	roomSecret []byte,
) (*PeerSession, error) {
	if expectedHostPeerID == "" {
		return nil, errors.New("expectedHostPeerID is required")
	}
	tr := &quic.Transport{Conn: newICEPacketConn(iceConn)}
	conn, err := tr.Dial(ctx, fixedICEPeerAddr, ClientTLSConfig(id, expectedHostPeerID), DefaultQUICConfig())
	if err != nil {
		_ = tr.Close()
		return nil, fmt.Errorf("quic dial: %w", err)
	}

	var frame admitFrame
	if len(roomSecret) == 0 {
		frame = admitFrame{Kind: "friend"}
	} else {
		mac, err := AdmissionMAC(roomSecret, conn.ConnectionState().TLS)
		if err != nil {
			_ = conn.CloseWithError(0x201, "ekm error")
			_ = tr.Close()
			return nil, err
		}
		frame = admitFrame{MAC: base64.RawURLEncoding.EncodeToString(mac)}
	}

	admitStream, err := conn.OpenStreamSync(ctx)
	if err != nil {
		_ = conn.CloseWithError(0x202, "open admit stream")
		_ = tr.Close()
		return nil, fmt.Errorf("open admit stream: %w", err)
	}
	_ = admitStream.SetDeadline(time.Now().Add(5 * time.Second))

	if err := json.NewEncoder(admitStream).Encode(frame); err != nil {
		_ = admitStream.Close()
		_ = conn.CloseWithError(0x203, "write admit")
		_ = tr.Close()
		return nil, fmt.Errorf("write admit frame: %w", err)
	}
	var resp admitResp
	if err := json.NewDecoder(io.LimitReader(admitStream, 4096)).Decode(&resp); err != nil {
		_ = admitStream.Close()
		_ = conn.CloseWithError(0x204, "read admit ack")
		_ = tr.Close()
		return nil, fmt.Errorf("decode admit resp: %w", err)
	}
	_ = admitStream.Close()
	if !resp.OK {
		_ = conn.CloseWithError(0x205, "admit rejected")
		_ = tr.Close()
		return nil, fmt.Errorf("admission rejected: %s", resp.Error)
	}

	return &PeerSession{
		Conn:       conn,
		RemotePeer: expectedHostPeerID,
		Transport:  tr,
		ICEConn:    iceConn,
		Agent:      agent,
	}, nil
}

// NewICEAgent creates a UDP4+UDP6 pion/ice v4 agent with optional custom transport.Net.
// Link-local IPv6 addresses are filtered out so global IPv6 works cleanly without needing
// Go's detached net.zoneCache on Android API 30+.
func NewICEAgent(customNet transport.Net, opts ...ice.AgentOption) (*ice.Agent, error) {
	base := []ice.AgentOption{
		ice.WithNetworkTypes([]ice.NetworkType{ice.NetworkTypeUDP4, ice.NetworkTypeUDP6}),
		ice.WithMulticastDNSMode(ice.MulticastDNSModeDisabled),
		ice.WithIPFilter(func(ip net.IP) bool {
			if ip == nil {
				return false
			}
			if ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || ip.IsMulticast() || ip.IsUnspecified() {
				return false
			}
			return true
		}),
	}
	if customNet != nil {
		base = append(base, ice.WithNet(customNet))
	}
	base = append(base, opts...)
	return ice.NewAgentWithOptions(base...)
}

// NetInterfaceInfo captures a network interface and its addresses for Phase 0 probing.
type NetInterfaceInfo struct {
	Name  string   `json:"name"`
	Index int      `json:"index"`
	Flags string   `json:"flags"`
	Addrs []string `json:"addrs"`
}

// NetProbeResult compares Go stdlib net.Interfaces() vs wlynxg/anet.Interfaces()
// (which pion/transport/v5 stdnet uses internally on Android API 30+).
type NetProbeResult struct {
	StdlibCount int                `json:"stdlibCount"`
	StdlibError string             `json:"stdlibError,omitempty"`
	StdlibIfs   []NetInterfaceInfo `json:"stdlibIfs,omitempty"`
	AnetCount   int                `json:"anetCount"`
	AnetError   string             `json:"anetError,omitempty"`
	AnetIfs     []NetInterfaceInfo `json:"anetIfs,omitempty"`
}

// ProbeNetInterfaces inspects both Go stdlib net.Interfaces() and wlynxg/anet.Interfaces().
func ProbeNetInterfaces() NetProbeResult {
	var res NetProbeResult

	if ifs, err := net.Interfaces(); err != nil {
		res.StdlibError = err.Error()
	} else {
		res.StdlibCount = len(ifs)
		for _, ifi := range ifs {
			info := NetInterfaceInfo{
				Name:  ifi.Name,
				Index: ifi.Index,
				Flags: ifi.Flags.String(),
			}
			if addrs, aerr := ifi.Addrs(); aerr == nil {
				for _, a := range addrs {
					info.Addrs = append(info.Addrs, a.String())
				}
			}
			res.StdlibIfs = append(res.StdlibIfs, info)
		}
	}

	if ifs, err := anet.Interfaces(); err != nil {
		res.AnetError = err.Error()
	} else {
		res.AnetCount = len(ifs)
		for _, ifi := range ifs {
			info := NetInterfaceInfo{
				Name:  ifi.Name,
				Index: ifi.Index,
				Flags: ifi.Flags.String(),
			}
			if addrs, aerr := anet.InterfaceAddrsByInterface(&ifi); aerr == nil {
				for _, a := range addrs {
					info.Addrs = append(info.Addrs, a.String())
				}
			}
			res.AnetIfs = append(res.AnetIfs, info)
		}
	}

	return res
}
