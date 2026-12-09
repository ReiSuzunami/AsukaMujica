package main

import (
	"bufio"
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"os"
	"os/signal"
	"sync"
	"syscall"
	"time"
)

type rpcRequest struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id,omitempty"`
	Method  string          `json:"method"`
	Params  json.RawMessage `json:"params,omitempty"`
}

type rpcError struct {
	Code    int    `json:"code"`
	Message string `json:"message"`
}

type rpcResponse struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id"`
	Result  any             `json:"result,omitempty"`
	Error   *rpcError       `json:"error,omitempty"`
}

// MCPServer exposes Listen Together guest-peer tools over local stdio JSON-RPC 2.0 (spec §6).
type MCPServer struct {
	peer *GuestPeer
}

func NewMCPServer(peer *GuestPeer) *MCPServer {
	return &MCPServer{peer: peer}
}

func (s *MCPServer) ServeStdio(ctx context.Context, r io.Reader, w io.Writer) error {
	var writeMu sync.Mutex
	enc := json.NewEncoder(w)
	writeResp := func(resp rpcResponse) {
		writeMu.Lock()
		_ = enc.Encode(resp)
		writeMu.Unlock()
	}

	lines := make(chan []byte, 16)
	scanErrCh := make(chan error, 1)
	go func() {
		sc := bufio.NewScanner(r)
		sc.Buffer(make([]byte, 64*1024), 1024*1024)
		for sc.Scan() {
			cp := append([]byte(nil), sc.Bytes()...)
			select {
			case lines <- cp:
			case <-ctx.Done():
				scanErrCh <- ctx.Err()
				return
			}
		}
		scanErrCh <- sc.Err()
		close(lines)
	}()

	var wg sync.WaitGroup
	defer wg.Wait()
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case line, ok := <-lines:
			if !ok {
				return <-scanErrCh
			}
			if len(line) == 0 {
				continue
			}
			var req rpcRequest
			if err := json.Unmarshal(line, &req); err != nil {
				writeResp(rpcResponse{JSONRPC: "2.0", ID: json.RawMessage("null"), Error: &rpcError{Code: -32700, Message: "parse error"}})
				continue
			}
			if req.JSONRPC != "2.0" || req.Method == "" {
				if len(req.ID) > 0 {
					writeResp(rpcResponse{JSONRPC: "2.0", ID: req.ID, Error: &rpcError{Code: -32600, Message: "invalid request"}})
				}
				continue
			}
			if len(req.ID) == 0 {
				continue
			}
			// Dispatch concurrently so long-running listen() calls never block now_playing() or leave_room().
			wg.Add(1)
			go func(r rpcRequest) {
				defer wg.Done()
				writeResp(s.handleRequest(ctx, r))
			}(req)
		}
	}
}

func (s *MCPServer) handleRequest(ctx context.Context, req rpcRequest) rpcResponse {
	switch req.Method {
	case "initialize":
		return rpcResponse{
			JSONRPC: "2.0",
			ID:      req.ID,
			Result: map[string]any{
				"protocolVersion": "2024-11-05",
				"capabilities":    map[string]any{"tools": map[string]any{}},
				"serverInfo":      map[string]any{"name": "asuka-lt-mcp", "version": "0.2.0"},
			},
		}
	case "ping":
		return rpcResponse{JSONRPC: "2.0", ID: req.ID, Result: map[string]any{}}
	case "tools/list":
		return rpcResponse{JSONRPC: "2.0", ID: req.ID, Result: map[string]any{"tools": toolDefinitions()}}
	case "tools/call":
		var params struct {
			Name      string          `json:"name"`
			Arguments json.RawMessage `json:"arguments"`
		}
		if err := json.Unmarshal(req.Params, &params); err != nil {
			return rpcResponse{JSONRPC: "2.0", ID: req.ID, Error: &rpcError{Code: -32602, Message: "invalid params"}}
		}
		res, err := s.callTool(ctx, params.Name, params.Arguments)
		if err != nil {
			return rpcResponse{
				JSONRPC: "2.0",
				ID:      req.ID,
				Result: map[string]any{
					"isError": true,
					"content": []map[string]any{{"type": "text", "text": err.Error()}},
				},
			}
		}
		raw, _ := json.Marshal(res)
		return rpcResponse{
			JSONRPC: "2.0",
			ID:      req.ID,
			Result: map[string]any{
				"content": []map[string]any{{"type": "text", "text": string(raw)}},
			},
		}
	default:
		return rpcResponse{JSONRPC: "2.0", ID: req.ID, Error: &rpcError{Code: -32601, Message: "method not found"}}
	}
}

func (s *MCPServer) callTool(ctx context.Context, name string, args json.RawMessage) (any, error) {
	switch name {
	case "join_room":
		var a struct {
			JoinURL   string `json:"joinUrl"`
			SignalURL string `json:"signalUrl"`
		}
		if err := json.Unmarshal(args, &a); err != nil {
			return nil, err
		}
		rid, err := s.peer.Join(a.JoinURL, a.SignalURL)
		if err != nil {
			return nil, err
		}
		return map[string]any{"joined": true, "roomId": rid}, nil
	case "leave_room":
		s.peer.Leave()
		return map[string]any{"left": true}, nil
	case "now_playing":
		return s.peer.NowPlaying(), nil
	case "get_queue":
		return s.peer.GetQueue(), nil
	case "get_lyrics":
		return s.peer.GetLyrics(), nil
	case "listen":
		pullCtx, cancel := context.WithTimeout(ctx, 60*time.Second)
		defer cancel()
		return s.peer.Listen(pullCtx)
	case "control":
		var a struct {
			Action     string `json:"action"`
			PositionMs int64  `json:"positionMs"`
		}
		if err := json.Unmarshal(args, &a); err != nil {
			return nil, err
		}
		return s.peer.Control(ctx, a.Action, a.PositionMs)
	default:
		return nil, fmt.Errorf("unknown tool %q", name)
	}
}

func toolDefinitions() []map[string]any {
	return []map[string]any{
		{
			"name":        "join_room",
			"description": "Join a Listen Together room as a headless PQC guest peer using a mygo-music://jam/join?... invite URL or 6-char room code.",
			"inputSchema": map[string]any{
				"type":     "object",
				"required": []string{"joinUrl"},
				"properties": map[string]any{
					"joinUrl":   map[string]any{"type": "string"},
					"signalUrl": map[string]any{"type": "string"},
				},
			},
		},
		{
			"name":        "leave_room",
			"description": "Leave the current Listen Together room and clean up temporary audio files.",
			"inputSchema": map[string]any{"type": "object", "properties": map[string]any{}},
		},
		{
			"name":        "now_playing",
			"description": "Return current track metadata, synced elapsed position, active lyric line, and room status.",
			"inputSchema": map[string]any{"type": "object", "properties": map[string]any{}},
		},
		{
			"name":        "get_queue",
			"description": "Return the current shared Listen Together queue and playback mode.",
			"inputSchema": map[string]any{"type": "object", "properties": map[string]any{}},
		},
		{
			"name":        "get_lyrics",
			"description": "Return synced lyrics for the active track if shared by the source peer.",
			"inputSchema": map[string]any{"type": "object", "properties": map[string]any{}},
		},
		{
			"name":        "listen",
			"description": "Pull the currently playing track's audio blob on demand into a room-scoped temporary file for multimodal audio inspection.",
			"inputSchema": map[string]any{"type": "object", "properties": map[string]any{}},
		},
		{
			"name":        "control",
			"description": "Send a playback control intent (play, pause, next, prev, seek) and await host ack when guestPolicy is full.",
			"inputSchema": map[string]any{
				"type":     "object",
				"required": []string{"action"},
				"properties": map[string]any{
					"action":     map[string]any{"type": "string", "enum": []string{"play", "pause", "next", "prev", "seek"}},
					"positionMs": map[string]any{"type": "integer"},
				},
			},
		},
	}
}

func runCLI() int {
	joinURL := flag.String("join-url", os.Getenv("LT_JOIN_URL"), "optional mygo-music://jam/join?... URL or 6-char room code to join immediately on startup")
	signalURL := flag.String("signal-url", os.Getenv("LT_SIGNAL_URL"), "optional signaling server override")
	flag.Parse()

	peer, err := NewGuestPeer("")
	if err != nil {
		fmt.Fprintf(os.Stderr, "lt-mcp init failed: %v\n", err)
		return 1
	}
	defer peer.Close()

	if *joinURL != "" {
		if _, err := peer.Join(*joinURL, *signalURL); err != nil {
			fmt.Fprintf(os.Stderr, "lt-mcp join failed: %v\n", err)
			return 1
		}
	}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	srv := NewMCPServer(peer)
	if err := srv.ServeStdio(ctx, os.Stdin, os.Stdout); err != nil && ctx.Err() == nil {
		fmt.Fprintf(os.Stderr, "lt-mcp stdio error: %v\n", err)
		return 1
	}
	return 0
}

func main() {
	os.Exit(runCLI())
}
