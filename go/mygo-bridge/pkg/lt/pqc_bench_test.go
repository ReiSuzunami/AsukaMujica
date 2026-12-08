package lt

import (
	"context"
	"crypto/rand"
	"crypto/tls"
	"slices"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/pion/ice/v4"
	"github.com/pion/logging"
	"github.com/pion/transport/v5/vnet"
)

func TestIdentityAndAdmissionVectors(t *testing.T) {
	// Algorithm-tagged peerId must separate identical raw public key bytes across algorithms.
	raw := []byte("0123456789abcdef0123456789abcdef")
	idML := PeerID(AlgMLDSA44, raw)
	idEd := PeerID(AlgEd25519, raw)
	if idML == idEd {
		t.Fatalf("peerId collision across algorithms: %s", idML)
	}
	if len(idML) != 43 || len(idEd) != 43 {
		t.Fatalf("unexpected base64url_nopad SHA-256 length: ml=%d ed=%d", len(idML), len(idEd))
	}

	// RoomSlot must be deterministic and 43 chars.
	secret := []byte("1234567890abcdef")
	slot1 := RoomSlot(secret)
	slot2 := RoomSlot(secret)
	if slot1 != slot2 || len(slot1) != 43 {
		t.Fatalf("invalid roomSlot: %q vs %q", slot1, slot2)
	}

	// Generate ML-DSA-44 and Ed25519 identities and verify leaf cert round-trip.
	for _, alg := range []string{AlgMLDSA44, AlgEd25519} {
		id, err := GenerateIdentity(alg)
		if err != nil {
			t.Fatalf("GenerateIdentity(%s): %v", alg, err)
		}
		gotPeer, gotAlg, err := PeerIDFromCert(id.TLSCert.Leaf)
		if err != nil {
			t.Fatalf("PeerIDFromCert(%s): %v", alg, err)
		}
		if gotPeer != id.PeerID || gotAlg != alg {
			t.Fatalf("cert mismatch: got (%s,%s) want (%s,%s)", gotPeer, gotAlg, id.PeerID, alg)
		}
		srvCfg := ServerTLSConfig(id)
		cliCfg := ClientTLSConfig(id, id.PeerID)
		if !srvCfg.SessionTicketsDisabled || !cliCfg.SessionTicketsDisabled {
			t.Fatalf("SessionTicketsDisabled must be true on both sides")
		}
		if len(srvCfg.CurvePreferences) != 1 || srvCfg.CurvePreferences[0] != tls.X25519MLKEM768 {
			t.Fatalf("server CurvePreferences must be locked to X25519MLKEM768")
		}
		if len(cliCfg.CurvePreferences) != 1 || cliCfg.CurvePreferences[0] != tls.X25519MLKEM768 {
			t.Fatalf("client CurvePreferences must be locked to X25519MLKEM768")
		}
		t.Logf("alg=%s peerId=%s rawPubBytes=%d certDERBytes=%d", alg, id.PeerID, len(id.RawPub), len(id.CertDER))
	}
}

func TestAdmissionRejectsWrongPeerAndWrongSecret(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	hostID, err := GenerateIdentity(AlgMLDSA44)
	if err != nil {
		t.Fatal(err)
	}
	guestID, err := GenerateIdentity(AlgMLDSA44)
	if err != nil {
		t.Fatal(err)
	}
	otherID, err := GenerateIdentity(AlgMLDSA44)
	if err != nil {
		t.Fatal(err)
	}

	// 0. Empty expectedHostPeerID must be rejected fail-closed.
	{
		subCtx, subCancel := context.WithTimeout(ctx, 2*time.Second)
		hICE, gICE, hAg, gAg := mustPairLoopbackICE(t, subCtx)
		if _, err := DialQUICOverICE(subCtx, gAg, gICE, guestID, "", []byte("secret-ok-123456")); err == nil {
			t.Fatal("expected DialQUICOverICE to reject empty expectedHostPeerID")
		}
		subCancel()
		_ = hICE.Close()
		_ = gICE.Close()
		_ = hAg.Close()
		_ = gAg.Close()
	}

	// 1. Wrong expectedHostPeerID must fail during TLS VerifyConnection.
	{
		subCtx, subCancel := context.WithTimeout(ctx, 3*time.Second)
		hICE, gICE, hAg, gAg := mustPairLoopbackICE(t, subCtx)
		var wg sync.WaitGroup
		var hErr, gErr error
		wg.Add(2)
		go func() {
			defer wg.Done()
			s, err := AcceptQUICOverICE(subCtx, hAg, hICE, hostID, []byte("secret-ok-123456"))
			if s != nil {
				_ = s.Close()
			}
			hErr = err
		}()
		go func() {
			defer wg.Done()
			s, err := DialQUICOverICE(subCtx, gAg, gICE, guestID, otherID.PeerID, []byte("secret-ok-123456"))
			if s != nil {
				_ = s.Close()
			}
			gErr = err
			subCancel() // Stop server accept loop once client rejects mismatched peerId.
		}()
		wg.Wait()
		subCancel()
		if gErr == nil {
			t.Fatalf("expected guest dial to fail on mismatched host peerId, hErr=%v", hErr)
		}
		_ = hICE.Close()
		_ = gICE.Close()
		_ = hAg.Close()
		_ = gAg.Close()
	}

	// 2. Wrong roomSecret must fail AdmissionMAC verification.
	{
		subCtx, subCancel := context.WithTimeout(ctx, 3*time.Second)
		hICE, gICE, hAg, gAg := mustPairLoopbackICE(t, subCtx)
		var wg sync.WaitGroup
		var hErr, gErr error
		wg.Add(2)
		go func() {
			defer wg.Done()
			s, err := AcceptQUICOverICE(subCtx, hAg, hICE, hostID, []byte("secret-real-1234"))
			if s != nil {
				_ = s.Close()
			}
			hErr = err
		}()
		go func() {
			defer wg.Done()
			s, err := DialQUICOverICE(subCtx, gAg, gICE, guestID, hostID.PeerID, []byte("secret-evil-9999"))
			if s != nil {
				_ = s.Close()
			}
			gErr = err
		}()
		wg.Wait()
		subCancel()
		if hErr == nil || gErr == nil {
			t.Fatalf("expected admission failure on wrong secret: hErr=%v gErr=%v", hErr, gErr)
		}
		_ = hICE.Close()
		_ = gICE.Close()
		_ = hAg.Close()
		_ = gAg.Close()
	}
}

func mustPairLoopbackICE(t *testing.T, ctx context.Context) (*ice.Conn, *ice.Conn, *ice.Agent, *ice.Agent) {
	t.Helper()
	lf := logging.NewDefaultLoggerFactory()
	lf.DefaultLogLevel = logging.LogLevelError

	wan, err := vnet.NewRouter(&vnet.RouterConfig{
		CIDR:          "10.20.0.0/24",
		LoggerFactory: lf,
	})
	if err != nil {
		t.Fatal(err)
	}
	netA, err := vnet.NewNet(&vnet.NetConfig{StaticIPs: []string{"10.20.0.10"}})
	if err != nil {
		t.Fatal(err)
	}
	netB, err := vnet.NewNet(&vnet.NetConfig{StaticIPs: []string{"10.20.0.20"}})
	if err != nil {
		t.Fatal(err)
	}
	if err := wan.AddNet(netA); err != nil {
		t.Fatal(err)
	}
	if err := wan.AddNet(netB); err != nil {
		t.Fatal(err)
	}
	if err := wan.Start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = wan.Stop() })

	hAg, err := NewICEAgent(netA, ice.WithLoggerFactory(lf))
	if err != nil {
		t.Fatal(err)
	}
	gAg, err := NewICEAgent(netB, ice.WithLoggerFactory(lf))
	if err != nil {
		_ = hAg.Close()
		t.Fatal(err)
	}
	return connectICEAgents(t, ctx, hAg, gAg)
}

func connectICEAgents(t *testing.T, ctx context.Context, hAg, gAg *ice.Agent) (*ice.Conn, *ice.Conn, *ice.Agent, *ice.Agent) {
	t.Helper()
	hU, hP, err := hAg.GetLocalUserCredentials()
	if err != nil {
		t.Fatal(err)
	}
	gU, gP, err := gAg.GetLocalUserCredentials()
	if err != nil {
		t.Fatal(err)
	}
	_ = hAg.OnCandidate(func(c ice.Candidate) {
		if c != nil {
			_ = gAg.AddRemoteCandidate(c)
		}
	})
	_ = gAg.OnCandidate(func(c ice.Candidate) {
		if c != nil {
			_ = hAg.AddRemoteCandidate(c)
		}
	})
	if err := hAg.GatherCandidates(); err != nil {
		t.Fatal(err)
	}
	if err := gAg.GatherCandidates(); err != nil {
		t.Fatal(err)
	}

	var hICE, gICE *ice.Conn
	var hErr, gErr error
	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		hICE, hErr = hAg.Accept(ctx, gU, gP)
	}()
	go func() {
		defer wg.Done()
		gICE, gErr = gAg.Dial(ctx, hU, hP)
	}()
	wg.Wait()
	if hErr != nil {
		t.Fatalf("host ICE accept: %v", hErr)
	}
	if gErr != nil {
		t.Fatalf("guest ICE dial: %v", gErr)
	}
	return hICE, gICE, hAg, gAg
}

func percentile(sorted []time.Duration, p float64) time.Duration {
	if len(sorted) == 0 {
		return 0
	}
	idx := int(float64(len(sorted)-1) * p)
	if idx < 0 {
		idx = 0
	}
	if idx >= len(sorted) {
		idx = len(sorted) - 1
	}
	return sorted[idx]
}

// TestPQCHandshakeBudgetOverLossyVNet answers Phase 0 Veto Question 2:
// Compare X25519MLKEM768 + ML-DSA-44 vs Ed25519 over pion/transport/v5/vnet
// with 2% packet loss, 1500 MTU enforcement, and realistic WAN latency (~55ms RTT).
func TestPQCHandshakeBudgetOverLossyVNet(t *testing.T) {
	if testing.Short() {
		t.Skip("skipping 40-trial lossy vnet PQC benchmark in -short mode")
	}
	const (
		trials     = 40
		lossPct    = 2
		maxUDPPayl = 1472 // 1500 MTU - 20 IPv4 - 8 UDP
	)

	lf := logging.NewDefaultLoggerFactory()
	lf.DefaultLogLevel = logging.LogLevelError

	for _, alg := range []string{AlgMLDSA44, AlgEd25519} {
		alg := alg
		t.Run(alg, func(t *testing.T) {
			// Build a WAN router with 25ms one-way min delay + 5ms jitter (~55ms RTT)
			// and strict 1500-byte MTU enforcement.
			wan, err := vnet.NewRouter(&vnet.RouterConfig{
				CIDR:          "10.10.0.0/16",
				MinDelay:      25 * time.Millisecond,
				MaxJitter:     5 * time.Millisecond,
				LoggerFactory: lf,
			})
			if err != nil {
				t.Fatal(err)
			}
			var mtuDrops atomic.Int64
			wan.AddChunkFilter(func(c vnet.Chunk) bool {
				if len(c.UserData()) > maxUDPPayl {
					mtuDrops.Add(1)
					return false
				}
				return true
			})

			netA, err := vnet.NewNet(&vnet.NetConfig{StaticIPs: []string{"10.10.0.10"}})
			if err != nil {
				t.Fatal(err)
			}
			netB, err := vnet.NewNet(&vnet.NetConfig{StaticIPs: []string{"10.10.0.20"}})
			if err != nil {
				t.Fatal(err)
			}
			lossA, err := vnet.NewLossFilter(netA, lossPct, vnet.WithLossSeed(20260401))
			if err != nil {
				t.Fatal(err)
			}
			lossB, err := vnet.NewLossFilter(netB, lossPct, vnet.WithLossSeed(20260402))
			if err != nil {
				t.Fatal(err)
			}
			if err := wan.AddNet(lossA); err != nil {
				t.Fatal(err)
			}
			if err := wan.AddNet(lossB); err != nil {
				t.Fatal(err)
			}
			if err := wan.Start(); err != nil {
				t.Fatal(err)
			}
			defer wan.Stop()

			// Establish ICE pair once per trial batch OR per trial — let's measure QUIC PQC handshake
			// AND full ICE+QUIC handshake on a fresh ICE pair for each trial so packet loss hits real
			// Initial/Handshake flights every time.
			quicDurations := make([]time.Duration, 0, trials)
			totalDurations := make([]time.Duration, 0, trials)

			hostID, err := GenerateIdentity(alg)
			if err != nil {
				t.Fatal(err)
			}
			guestID, err := GenerateIdentity(alg)
			if err != nil {
				t.Fatal(err)
			}
			secret := make([]byte, 16)
			_, _ = rand.Read(secret)

			var failures int
			for i := 0; i < trials; i++ {
				ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
				tTotal := time.Now()

				hAg, err := NewICEAgent(netA, ice.WithLoggerFactory(lf))
				if err != nil {
					cancel()
					t.Fatal(err)
				}
				gAg, err := NewICEAgent(netB, ice.WithLoggerFactory(lf))
				if err != nil {
					_ = hAg.Close()
					cancel()
					t.Fatal(err)
				}

				hICE, gICE, _, _ := connectICEAgents(t, ctx, hAg, gAg)

				tQUIC := time.Now()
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
					failures++
					t.Logf("trial %d failed: hErr=%v gErr=%v", i, hErr, gErr)
				} else {
					quicDurations = append(quicDurations, time.Since(tQUIC))
					totalDurations = append(totalDurations, time.Since(tTotal))
					// Verify key exchange really used X25519MLKEM768.
					cs := gSess.Conn.ConnectionState().TLS
					if cs.CurveID != tls.X25519MLKEM768 {
						t.Fatalf("unexpected CurveID: %v, want X25519MLKEM768", cs.CurveID)
					}
					_ = hSess.Close()
					_ = gSess.Close()
				}
				cancel()
			}

			slices.Sort(quicDurations)
			slices.Sort(totalDurations)

			qP50 := percentile(quicDurations, 0.50)
			qP95 := percentile(quicDurations, 0.95)
			qMax := quicDurations[len(quicDurations)-1]
			tP50 := percentile(totalDurations, 0.50)
			tP95 := percentile(totalDurations, 0.95)
			tMax := totalDurations[len(totalDurations)-1]

			t.Logf("[%s] certDER=%dB trials=%d failures=%d mtuDrops=%d | QUIC+Admit p50=%v p95=%v max=%v | ICE+QUIC+Admit p50=%v p95=%v max=%v",
				alg, len(hostID.CertDER), trials, failures, mtuDrops.Load(),
				qP50.Round(time.Millisecond), qP95.Round(time.Millisecond), qMax.Round(time.Millisecond),
				tP50.Round(time.Millisecond), tP95.Round(time.Millisecond), tMax.Round(time.Millisecond),
			)

			if failures > 0 {
				t.Errorf("%s had %d/%d handshake failures", alg, failures, trials)
			}
			if mtuDrops.Load() > 0 {
				t.Errorf("%s emitted %d packets exceeding 1500 MTU", alg, mtuDrops.Load())
			}
			if qP95 >= 800*time.Millisecond {
				t.Errorf("%s QUIC+Admit p95=%v exceeded 800ms Phase 0 budget", alg, qP95)
			}
		})
	}
}
