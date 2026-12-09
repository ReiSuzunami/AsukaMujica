package lt

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/pion/ice/v4"
	"github.com/pion/logging"
	"github.com/pion/stun/v4"
)

// ParseJoinURL parses a mygo-music://jam/join?r=<secret>&p=<hostPeerId>[&s=<server>] invite link.
func ParseJoinURL(raw string) (roomSecret []byte, hostPeerID string, serverURL string, err error) {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil {
		// Never wrap url.Parse error: it echoes the raw invite URL containing room secret.
		return nil, "", "", errors.New("invalid join url format")
	}
	if u.Scheme != "mygo-music" || u.Host != "jam" || strings.Trim(u.Path, "/") != "join" {
		return nil, "", "", errors.New("unsupported join url scheme or path")
	}
	q := u.Query()
	rVal := strings.TrimSpace(q.Get("r"))
	pVal := strings.TrimSpace(q.Get("p"))
	sVal := strings.TrimSpace(q.Get("s"))
	if rVal == "" || pVal == "" {
		return nil, "", "", errors.New("join url missing required r or p parameter")
	}
	sec, err := base64.RawURLEncoding.DecodeString(rVal)
	if err != nil || len(sec) < 16 {
		return nil, "", "", errors.New("invalid room secret in join url")
	}
	if len(pVal) != 43 {
		return nil, "", "", errors.New("invalid host peerId in join url")
	}
	return sec, pVal, sVal, nil
}

// joinSignalURL is the server a full invite link names. Default-server links omit s=, so a
// missing s= means DefaultSignalURL, never the guest's own custom-server override.
func joinSignalURL(linkServer string) string {
	if s := strings.TrimSpace(linkServer); s != "" {
		return s
	}
	return DefaultSignalURL
}

// codeSignalURL is where a 6-char code is looked up: the guest's configured server, else the default.
func codeSignalURL(override string) string {
	if s := strings.TrimSpace(override); s != "" {
		return s
	}
	return DefaultSignalURL
}

// FormatJoinURL builds a canonical Jam invite deep link.
func FormatJoinURL(roomSecret []byte, hostPeerID, serverURL string) string {
	v := url.Values{}
	v.Set("r", base64.RawURLEncoding.EncodeToString(roomSecret))
	v.Set("p", hostPeerID)
	trimmed := strings.TrimRight(strings.TrimSpace(serverURL), "/")
	if trimmed != "" && trimmed != DefaultSignalURL {
		v.Set("s", trimmed)
	}
	return "mygo-music://jam/join?" + v.Encode()
}

type signalICEPayload struct {
	Ufrag      string   `json:"ufrag"`
	Pwd        string   `json:"pwd"`
	Candidates []string `json:"candidates"`
	Seq        int64    `json:"seq,omitempty"`
	OfferSeq   int64    `json:"offerSeq,omitempty"`
}

type turnCredsResp struct {
	URLs     []string `json:"urls"`
	Username string   `json:"username"`
	Password string   `json:"password"`
	TTL      int      `json:"ttl"`
}

func (r *RoomSession) resolveICEURIs(ctx context.Context) ([]*stun.URI, error) {
	if r.cfg.TurnURL != "" {
		return parseICEURIs([]string{r.cfg.TurnURL}, r.cfg.TurnUser, r.cfg.TurnPass)
	}
	if r.cfg.SignalURL == "" {
		return nil, nil
	}
	endpoint := strings.TrimRight(r.cfg.SignalURL, "/") + "/turn-creds?slot=" + url.QueryEscape(r.RoomSlot)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, nil)
	if err != nil {
		return nil, nil
	}
	resp, err := r.httpCli.Do(req)
	if err != nil {
		return nil, nil
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, nil
	}
	var tc turnCredsResp
	if err := json.NewDecoder(io.LimitReader(resp.Body, 8*1024)).Decode(&tc); err != nil {
		return nil, nil
	}
	return parseICEURIs(tc.URLs, tc.Username, tc.Password)
}

func parseHeaderSeq(resp *http.Response) int64 {
	raw := strings.TrimSpace(resp.Header.Get("X-LT-Seq"))
	if raw == "" {
		return 0
	}
	var seq int64
	_, _ = fmt.Sscanf(raw, "%d", &seq)
	return seq
}

func (r *RoomSession) postICE(ctx context.Context, endpoint string, env signalICEPayload) (int64, error) {
	raw, err := json.Marshal(env)
	if err != nil {
		return 0, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(raw))
	if err != nil {
		return 0, err
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := r.httpCli.Do(req)
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 {
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
		return 0, fmt.Errorf("signal POST status %d: %s", resp.StatusCode, strings.TrimSpace(string(body)))
	}
	if seq := parseHeaderSeq(resp); seq > 0 {
		return seq, nil
	}
	var ack struct {
		Seq int64 `json:"seq"`
	}
	_ = json.NewDecoder(io.LimitReader(resp.Body, 512)).Decode(&ack)
	return ack.Seq, nil
}

func (r *RoomSession) getICE(ctx context.Context, endpoint string) (signalICEPayload, int64, bool, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
	if err != nil {
		return signalICEPayload{}, 0, false, err
	}
	resp, err := r.httpCli.Do(req)
	if err != nil {
		return signalICEPayload{}, 0, false, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusRequestTimeout {
		return signalICEPayload{}, 0, true, nil
	}
	if resp.StatusCode >= 300 {
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
		return signalICEPayload{}, 0, false, fmt.Errorf("signal GET status %d: %s", resp.StatusCode, strings.TrimSpace(string(body)))
	}
	var env signalICEPayload
	if err := json.NewDecoder(io.LimitReader(resp.Body, 32*1024)).Decode(&env); err != nil {
		return signalICEPayload{}, 0, false, err
	}
	seq := parseHeaderSeq(resp)
	if seq == 0 {
		seq = env.Seq
	}
	return env, seq, false, nil
}

func (r *RoomSession) establishOnce(ctx context.Context) (*PeerSession, error) {
	lf := logging.NewDefaultLoggerFactory()
	lf.DefaultLogLevel = logging.LogLevelError

	uris, _ := r.resolveICEURIs(ctx)
	opts := []ice.AgentOption{ice.WithLoggerFactory(lf)}
	if len(uris) > 0 {
		opts = append(opts, ice.WithUrls(uris))
	}
	if r.cfg.RelayOnly {
		opts = append(opts, ice.WithCandidateTypes([]ice.CandidateType{ice.CandidateTypeRelay}))
	}

	agent, err := NewICEAgent(nil, opts...)
	if err != nil {
		return nil, tagConnErr(ReasonNetwork, err)
	}
	ufrag, pwd, err := agent.GetLocalUserCredentials()
	if err != nil {
		_ = agent.Close()
		return nil, tagConnErr(ReasonNetwork, err)
	}
	cands, err := gatherAllCandidates(ctx, agent, 8*time.Second)
	if err != nil {
		_ = agent.Close()
		return nil, tagConnErr(ReasonNetwork, err)
	}
	// room.waiting: the signal server answered this attempt (once per attempt), so the UI can
	// drop a stale "server unreachable" while it keeps waiting for the other side.
	signalOK := false
	markSignalOK := func() {
		if !signalOK {
			signalOK = true
			r.emitEvent("room.waiting", nil)
		}
	}

	base := strings.TrimRight(r.cfg.SignalURL, "/")
	if r.IsHost {
		r.offerNonce++
		offerNonce := r.offerNonce
		srvSeq, err := r.postICE(ctx, base+"/slot/"+r.RoomSlot+"/offer", signalICEPayload{
			Ufrag: ufrag, Pwd: pwd, Candidates: cands, Seq: offerNonce, OfferSeq: offerNonce,
		})
		if err != nil {
			_ = agent.Close()
			return nil, tagConnErr(ReasonSignalUnreachable, err)
		}
		markSignalOK()
		expectedOfferSeq := offerNonce
		if srvSeq > 0 {
			expectedOfferSeq = srvSeq
		}
		// Keep polling on the SAME offer across 15s long-poll timeouts until a matching answer arrives
		// or the offer ages out (10m, well inside server's 15m TTL).
		offerDeadline := time.Now().Add(10 * time.Minute)
		var ans signalICEPayload
		for {
			if time.Now().After(offerDeadline) {
				_ = agent.Close()
				return nil, errOfferRenew
			}
			got, ansSeq, timedOut, gerr := r.getICE(ctx, fmt.Sprintf("%s/slot/%s/answer?after=%d", base, r.RoomSlot, r.lastAnswerSeq))
			if gerr != nil {
				_ = agent.Close()
				return nil, tagConnErr(ReasonSignalUnreachable, gerr)
			}
			if timedOut {
				continue
			}
			if ansSeq > 0 {
				r.lastAnswerSeq = ansSeq
			}
			if got.OfferSeq != 0 && got.OfferSeq != expectedOfferSeq && got.OfferSeq != offerNonce {
				continue
			}
			ans = got
			break
		}
		for _, raw := range ans.Candidates {
			if c, cerr := ice.UnmarshalCandidate(raw); cerr == nil {
				_ = agent.AddRemoteCandidate(c)
			}
		}
		hsCtx, hsCancel := context.WithTimeout(ctx, 15*time.Second)
		iceConn, err := agent.Accept(hsCtx, ans.Ufrag, ans.Pwd)
		if err != nil {
			hsCancel()
			_ = agent.Close()
			return nil, tagConnErr(ReasonP2PLimited, err)
		}
		r.mu.Lock()
		pinnedGuest := r.admittedGuest
		r.mu.Unlock()
		sess, err := AcceptQUICOverICE(hsCtx, agent, iceConn, r.Identity, r.RoomSecret, pinnedGuest)
		hsCancel()
		if err != nil {
			_ = iceConn.Close()
			_ = agent.Close()
			if isForeignGuest(err) {
				return nil, errQuietRetry
			}
			return nil, tagConnErr(ReasonP2PLimited, err)
		}
		r.mu.Lock()
		firstAdmit := r.admittedGuest == ""
		if firstAdmit {
			r.admittedGuest = sess.RemotePeer
		}
		r.mu.Unlock()
		if firstAdmit {
			r.burnCodeAfterAdmit()
		}
		return sess, nil
	}

	var offer signalICEPayload
	var offerSrvSeq int64
	for {
		got, srvSeq, timedOut, gerr := r.getICE(ctx, fmt.Sprintf("%s/slot/%s/offer?after=%d", base, r.RoomSlot, r.lastOfferSeq))
		if gerr != nil {
			_ = agent.Close()
			return nil, tagConnErr(ReasonSignalUnreachable, gerr)
		}
		markSignalOK()
		if timedOut {
			continue
		}
		if srvSeq > 0 {
			r.lastOfferSeq = srvSeq
		}
		offer, offerSrvSeq = got, srvSeq
		break
	}
	ansOfferSeq := offerSrvSeq
	if ansOfferSeq == 0 {
		ansOfferSeq = offer.OfferSeq
		if ansOfferSeq == 0 {
			ansOfferSeq = offer.Seq
		}
	}
	if _, err := r.postICE(ctx, base+"/slot/"+r.RoomSlot+"/answer", signalICEPayload{
		Ufrag: ufrag, Pwd: pwd, Candidates: cands, Seq: ansOfferSeq, OfferSeq: ansOfferSeq,
	}); err != nil {
		_ = agent.Close()
		return nil, tagConnErr(ReasonSignalUnreachable, err)
	}
	for _, raw := range offer.Candidates {
		if c, cerr := ice.UnmarshalCandidate(raw); cerr == nil {
			_ = agent.AddRemoteCandidate(c)
		}
	}
	hsCtx, hsCancel := context.WithTimeout(ctx, 15*time.Second)
	iceConn, err := agent.Dial(hsCtx, offer.Ufrag, offer.Pwd)
	if err != nil {
		hsCancel()
		_ = agent.Close()
		return nil, tagConnErr(ReasonP2PLimited, err)
	}
	sess, err := DialQUICOverICE(hsCtx, agent, iceConn, r.Identity, r.cfg.ExpectedHostPeerID, r.RoomSecret)
	hsCancel()
	if err != nil {
		_ = iceConn.Close()
		_ = agent.Close()
		if isAdmissionRejection(err) {
			return nil, tagConnErr(ReasonRejected, err)
		}
		return nil, tagConnErr(ReasonP2PLimited, err)
	}
	return sess, nil
}

func parseICEURIs(rawURLs []string, user, pass string) ([]*stun.URI, error) {
	var uris []*stun.URI
	for _, raw := range rawURLs {
		if strings.TrimSpace(raw) == "" {
			continue
		}
		u, err := stun.ParseURI(raw)
		if err != nil {
			return nil, fmt.Errorf("parse stun/turn uri %q: %w", raw, err)
		}
		if u.Scheme == stun.SchemeTypeTURN || u.Scheme == stun.SchemeTypeTURNS {
			if user != "" {
				u.Username = user
			}
			if pass != "" {
				u.Password = pass
			}
		}
		uris = append(uris, u)
	}
	return uris, nil
}

func gatherAllCandidates(ctx context.Context, agent *ice.Agent, timeout time.Duration) ([]string, error) {
	var (
		mu    sync.Mutex
		cands []string
	)
	done := make(chan struct{})
	var once sync.Once
	if err := agent.OnCandidate(func(c ice.Candidate) {
		if c == nil {
			once.Do(func() { close(done) })
			return
		}
		mu.Lock()
		cands = append(cands, c.Marshal())
		mu.Unlock()
	}); err != nil {
		return nil, err
	}
	if err := agent.GatherCandidates(); err != nil {
		return nil, err
	}
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case <-done:
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-timer.C:
	}
	mu.Lock()
	defer mu.Unlock()
	return cands, nil
}

func selectedPairString(agent *ice.Agent) string {
	pair, err := agent.GetSelectedCandidatePair()
	if err != nil || pair == nil {
		return ""
	}
	return pair.String()
}
