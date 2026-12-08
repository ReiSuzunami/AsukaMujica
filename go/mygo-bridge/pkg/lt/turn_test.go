package lt

import (
	"context"
	"fmt"
	"net"
	"sync"
	"testing"
	"time"

	"github.com/pion/ice/v4"
	"github.com/pion/logging"
	"github.com/pion/stun/v4"
	"github.com/pion/transport/v5/vnet"
	"github.com/pion/turn/v5"
)

// TestSymmetricNATOverUDPTURN verifies pion/ice/v4 + pion/turn/v5 + quic-go PQC mTLS
// when both peers sit behind symmetric NATs and MUST relay via UDP TURN.
func TestSymmetricNATOverUDPTURN(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	lf := logging.NewDefaultLoggerFactory()
	lf.DefaultLogLevel = logging.LogLevelError

	wan, err := vnet.NewRouter(&vnet.RouterConfig{
		CIDR:          "198.51.100.0/24",
		MinDelay:      15 * time.Millisecond,
		LoggerFactory: lf,
	})
	if err != nil {
		t.Fatal(err)
	}

	turnNet, err := vnet.NewNet(&vnet.NetConfig{StaticIPs: []string{"198.51.100.10"}})
	if err != nil {
		t.Fatal(err)
	}
	if err := wan.AddNet(turnNet); err != nil {
		t.Fatal(err)
	}

	symNAT := &vnet.NATType{
		MappingBehavior:   vnet.EndpointAddrPortDependent,
		FilteringBehavior: vnet.EndpointAddrPortDependent,
	}
	lanA, err := vnet.NewRouter(&vnet.RouterConfig{
		CIDR:          "10.0.1.0/24",
		StaticIPs:     []string{"198.51.100.21"},
		NATType:       symNAT,
		LoggerFactory: lf,
	})
	if err != nil {
		t.Fatal(err)
	}
	lanB, err := vnet.NewRouter(&vnet.RouterConfig{
		CIDR:          "10.0.2.0/24",
		StaticIPs:     []string{"198.51.100.22"},
		NATType:       symNAT,
		LoggerFactory: lf,
	})
	if err != nil {
		t.Fatal(err)
	}
	netA, err := vnet.NewNet(&vnet.NetConfig{StaticIPs: []string{"10.0.1.5"}})
	if err != nil {
		t.Fatal(err)
	}
	netB, err := vnet.NewNet(&vnet.NetConfig{StaticIPs: []string{"10.0.2.5"}})
	if err != nil {
		t.Fatal(err)
	}
	if err := lanA.AddNet(netA); err != nil {
		t.Fatal(err)
	}
	if err := lanB.AddNet(netB); err != nil {
		t.Fatal(err)
	}
	if err := wan.AddRouter(lanA); err != nil {
		t.Fatal(err)
	}
	if err := wan.AddRouter(lanB); err != nil {
		t.Fatal(err)
	}
	if err := wan.Start(); err != nil {
		t.Fatal(err)
	}
	defer wan.Stop()

	turnConn, err := turnNet.ListenPacket("udp4", "198.51.100.10:3478")
	if err != nil {
		t.Fatal(err)
	}
	const (
		turnUser  = "ltuser"
		turnPass  = "ltpass"
		turnRealm = "asuka.lt"
	)
	authKey := turn.GenerateAuthKey(turnUser, turnRealm, turnPass)
	turnSrv, err := turn.NewServer(turn.ServerConfig{
		Realm: turnRealm,
		AuthHandler: func(ra *turn.RequestAttributes) (string, []byte, bool) {
			if ra.Username == turnUser && ra.Realm == turnRealm {
				return turnUser, authKey, true
			}
			return "", nil, false
		},
		PacketConnConfigs: []turn.PacketConnConfig{
			{
				PacketConn: turnConn,
				RelayAddressGenerator: &turn.RelayAddressGeneratorStatic{
					RelayAddress: net.ParseIP("198.51.100.10"),
					Address:      "198.51.100.10",
					Net:          turnNet,
				},
			},
		},
		LoggerFactory: lf,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer turnSrv.Close()

	turnURI, err := stun.ParseURI(fmt.Sprintf("turn:198.51.100.10:3478?transport=udp"))
	if err != nil {
		t.Fatal(err)
	}
	turnURI.Username = turnUser
	turnURI.Password = turnPass

	t0 := time.Now()
	hAg, err := NewICEAgent(netA,
		ice.WithUrls([]*stun.URI{turnURI}),
		ice.WithCandidateTypes([]ice.CandidateType{ice.CandidateTypeRelay}),
		ice.WithLoggerFactory(lf),
	)
	if err != nil {
		t.Fatal(err)
	}
	gAg, err := NewICEAgent(netB,
		ice.WithUrls([]*stun.URI{turnURI}),
		ice.WithCandidateTypes([]ice.CandidateType{ice.CandidateTypeRelay}),
		ice.WithLoggerFactory(lf),
	)
	if err != nil {
		_ = hAg.Close()
		t.Fatal(err)
	}

	hICE, gICE, _, _ := connectICEAgents(t, ctx, hAg, gAg)

	hostID, err := GenerateIdentity(AlgMLDSA44)
	if err != nil {
		t.Fatal(err)
	}
	guestID, err := GenerateIdentity(AlgMLDSA44)
	if err != nil {
		t.Fatal(err)
	}
	secret := []byte("sym-nat-turn-sec")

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
		t.Fatalf("TURN relay PQC handshake failed: hErr=%v gErr=%v", hErr, gErr)
	}
	defer hSess.Close()
	defer gSess.Close()

	t.Logf("Symmetric NAT x2 -> UDP TURN -> ML-DSA-44 + X25519MLKEM768 connected in %v", time.Since(t0).Round(time.Millisecond))
}
