package client

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"athena-golang/src/config"
	mcpmodel "athena-golang/src/mcp/model"
)

func TestMcpTransportHTTPAndStdioErrors(t *testing.T) {
	c := NewMcpTransportClient(config.MCPProperties{})

	// HTTP: CallTool error on init failure & RPC error
	cfg := mcpmodel.StreamableHTTPConfig{URL: "https://mcp.local/rpc"}
	c.httpClient = &http.Client{
		Transport: mcpRTFunc(func(r *http.Request) (*http.Response, error) {
			raw, _ := io.ReadAll(r.Body)
			var req map[string]any
			_ = json.Unmarshal(raw, &req)
			method, _ := req["method"].(string)
			h := make(http.Header)
			h.Set("Content-Type", "application/json")
			switch method {
			case "initialize":
				return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"jsonrpc":"2.0","id":1,"result":{"capabilities":{}}}`))}, nil
			case "notifications/initialized":
				return &http.Response{StatusCode: 202, Header: h, Body: io.NopCloser(strings.NewReader(""))}, nil
			case "tools/list":
				return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"jsonrpc":"2.0","id":2,"error":{"code":-32000,"message":"fail"}}`))}, nil
			case "tools/call":
				return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"jsonrpc":"2.0","id":2,"error":{"code":-32000,"message":"call fail"}}`))}, nil
			}
			return &http.Response{StatusCode: 400, Header: h, Body: io.NopCloser(strings.NewReader(""))}, nil
		}),
	}
	if _, err := c.Discover(context.Background(), cfg, nil); err == nil {
		t.Fatalf("expected error on HTTP tools/list RPC error")
	}
	if _, err := c.CallTool(context.Background(), cfg, nil, "echo", map[string]any{"a": 1}, time.Second); err == nil {
		t.Fatalf("expected error on HTTP tools/call RPC error")
	}

	// HTTP: invalid JSON body & invalid URL
	c.httpClient = &http.Client{
		Transport: mcpRTFunc(func(r *http.Request) (*http.Response, error) {
			h := make(http.Header)
			h.Set("Content-Type", "application/json")
			return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`not-json`))}, nil
		}),
	}
	if _, err := c.Discover(context.Background(), cfg, nil); err == nil {
		t.Fatalf("expected error on invalid JSON body")
	}
	if _, err := c.Discover(context.Background(), mcpmodel.StreamableHTTPConfig{URL: "://bad-url"}, nil); err == nil {
		t.Fatalf("expected error on invalid url")
	}

	// HTTP: 204 empty response when expecting response
	c.httpClient = &http.Client{
		Transport: mcpRTFunc(func(r *http.Request) (*http.Response, error) {
			return &http.Response{StatusCode: 204, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(""))}, nil
		}),
	}
	if _, err := c.Discover(context.Background(), cfg, nil); err == nil {
		t.Fatalf("expected error on 204 empty body")
	}

	// HTTP: CallTool init fail
	c.httpClient = &http.Client{
		Transport: mcpRTFunc(func(r *http.Request) (*http.Response, error) {
			return nil, errors.New("conn refused")
		}),
	}
	if _, err := c.CallTool(context.Background(), cfg, nil, "echo", nil, time.Second); err == nil {
		t.Fatalf("expected error on CallTool init fail")
	}

	// Stdio: paginated discovery + noise lines + non-matching ID + RPC error
	dir := t.TempDir()
	scriptPaginated := filepath.Join(dir, "mcp_page.sh")
	shPage := `#!/bin/sh
while IFS= read -r line; do
  case "$line" in
    *'"method":"initialize"'*)
      echo ''
      echo '{"jsonrpc":"2.0","id":999,"result":{}}'
      echo '{"jsonrpc":"2.0","id":1,"result":{"capabilities":{"tools":{}}}}'
      ;;
    *'"cursor":"p2"'*)
      echo '{"jsonrpc":"2.0","id":3,"result":{"tools":[{"name":"t2","description":"two","inputSchema":{"type":"object"}}]}}'
      ;;
    *'"method":"tools/list"'*)
      echo '{"jsonrpc":"2.0","id":2,"result":{"nextCursor":"p2","tools":[{"name":"t1","description":"one","inputSchema":{"type":"object"}}]}}'
      ;;
    *'"method":"tools/call"'*)
      echo '{"jsonrpc":"2.0","id":2,"error":{"code":-1,"message":"boom"}}'
      ;;
  esac
done
`
	if err := os.WriteFile(scriptPaginated, []byte(shPage), 0o700); err != nil {
		t.Fatalf("write script: %v", err)
	}
	stdioCfg := mcpmodel.StdioConfig{Command: scriptPaginated, Args: []string{"--ok"}, Cwd: dir}
	tools, err := c.Discover(context.Background(), stdioCfg, nil)
	if err != nil || len(tools) != 2 {
		t.Fatalf("Stdio paginated Discover failed: %+v %v", tools, err)
	}
	if _, err := c.CallTool(context.Background(), stdioCfg, nil, "t1", nil, 2*time.Second); err == nil {
		t.Fatalf("expected error on stdio CallTool RPC error")
	}

	// Stdio: process exits immediately without replying (EOF)
	scriptEOF := filepath.Join(dir, "mcp_eof.sh")
	if err := os.WriteFile(scriptEOF, []byte("#!/bin/sh\nexit 0\n"), 0o700); err != nil {
		t.Fatalf("write eof script: %v", err)
	}
	if _, err := c.Discover(context.Background(), mcpmodel.StdioConfig{Command: scriptEOF}, nil); err == nil {
		t.Fatalf("expected error on stdio EOF")
	}
	if _, err := c.CallTool(context.Background(), mcpmodel.StdioConfig{Command: scriptEOF}, nil, "t1", nil, time.Second); err == nil {
		t.Fatalf("expected error on stdio CallTool EOF")
	}

	// Stdio: control characters in args / env value
	if _, err := c.Discover(context.Background(), mcpmodel.StdioConfig{Command: scriptEOF, Args: []string{"bad\x00arg"}}, nil); err == nil {
		t.Fatalf("expected error on control char in arg")
	}
	if _, err := c.Discover(context.Background(), mcpmodel.StdioConfig{Command: scriptEOF}, map[string]string{"OK": "bad\nval"}); err == nil {
		t.Fatalf("expected error on control char in env")
	}
	if _, err := c.Discover(context.Background(), mcpmodel.StdioConfig{Command: scriptEOF, Cwd: "/nonexistent_dir_xyz"}, nil); err == nil {
		t.Fatalf("expected error on nonexistent cwd")
	}

	// parseToolsPage: non-string nextCursor & control chars in tool name
	var col []mcpmodel.DiscoveredMcpTool
	if _, err := parseToolsPage(map[string]any{"tools": []any{map[string]any{"name": "bad\x01name"}}}, &col); err == nil {
		t.Fatalf("expected error on control char in tool name")
	}
	if _, err := parseToolsPage(map[string]any{"tools": []any{map[string]any{"name": "ok", "inputSchema": map[string]any{"type": "object"}}}, "nextCursor": 123}, &col); err == nil {
		t.Fatalf("expected error for non-string nextCursor")
	}
	if !hasControl("a\x01b") || hasControl("abc") {
		t.Fatalf("hasControl unexpected")
	}
}
