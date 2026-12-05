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

type mcpRTFunc func(*http.Request) (*http.Response, error)

func (f mcpRTFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

type badCfg struct{}

func (badCfg) TransportType() string { return "bad" }

func TestMcpTransportHTTPAndSSE(t *testing.T) {
	t.Setenv("TEST_MCP_ENV", "ok")
	t.Setenv("ATHENA_SECRET", "ignored")
	c := NewMcpTransportClient(config.MCPProperties{StdioBaseEnvNames: "TEST_MCP_ENV, ATHENA_SECRET, ,"})
	if c.stdioBaseEnv["TEST_MCP_ENV"] != "ok" || c.stdioBaseEnv["ATHENA_SECRET"] != "" {
		t.Fatalf("filterBaseEnv unexpected: %+v", c.stdioBaseEnv)
	}

	// Unsupported transport
	if _, err := c.Discover(context.Background(), badCfg{}, nil); err == nil {
		t.Fatalf("expected unsupported transport error")
	}
	if _, err := c.CallTool(context.Background(), badCfg{}, nil, "t", nil, 0); err == nil {
		t.Fatalf("expected unsupported transport error")
	}

	// Streamable HTTP Discover (2 pages, first JSON, second SSE) + CallTool
	c.httpClient = &http.Client{
		Transport: mcpRTFunc(func(r *http.Request) (*http.Response, error) {
			raw, _ := io.ReadAll(r.Body)
			var req map[string]any
			_ = json.Unmarshal(raw, &req)
			method, _ := req["method"].(string)
			id, _ := req["id"].(float64)
			h := make(http.Header)
			h.Set("Mcp-Session-Id", "sid-1")
			switch method {
			case "initialize":
				h.Set("Content-Type", "application/json")
				return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"jsonrpc":"2.0","id":1,"result":{"capabilities":{"tools":{}}}}`))}, nil
			case "notifications/initialized":
				return &http.Response{StatusCode: 202, Header: h, Body: io.NopCloser(strings.NewReader(""))}, nil
			case "tools/list":
				params, _ := req["params"].(map[string]any)
				if params["cursor"] == nil {
					h.Set("Content-Type", "application/json")
					return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"jsonrpc":"2.0","id":2,"result":{"nextCursor":"p2","tools":[{"name":"echo","description":"Echo\u0000 tool","inputSchema":{"type":"object"}}]}}`))}, nil
				}
				h.Set("Content-Type", "text/event-stream")
				sse := "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{\"tools\":[{\"name\":\"ping\",\"inputSchema\":{\"type\":\"object\"}}]}}\n\n"
				return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(sse))}, nil
			case "tools/call":
				h.Set("Content-Type", "application/json")
				body, _ := json.Marshal(map[string]any{"jsonrpc": "2.0", "id": id, "result": map[string]any{"content": []any{"ok"}}})
				return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(string(body)))}, nil
			}
			return &http.Response{StatusCode: 500, Header: h, Body: io.NopCloser(strings.NewReader(""))}, nil
		}),
	}

	cfg := mcpmodel.StreamableHTTPConfig{URL: "https://mcp.local/rpc"}
	tools, err := c.Discover(context.Background(), cfg, map[string]string{"X-Test": "1"})
	if err != nil || len(tools) != 2 || tools[0].RemoteName != "echo" || tools[1].RemoteName != "ping" {
		t.Fatalf("Discover HTTP failed: %+v %v", tools, err)
	}
	res, err := c.CallTool(context.Background(), cfg, map[string]string{"X-Test": "1"}, "echo", nil, time.Second)
	if err != nil || res["content"] == nil {
		t.Fatalf("CallTool HTTP failed: %+v %v", res, err)
	}

	// HTTP error codes: 302 redirect, 401 denied, 500, transport error
	for _, status := range []int{302, 401, 500} {
		c.httpClient = &http.Client{Transport: mcpRTFunc(func(r *http.Request) (*http.Response, error) {
			return &http.Response{StatusCode: status, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(""))}, nil
		})}
		if _, err := c.Discover(context.Background(), cfg, nil); err == nil {
			t.Fatalf("expected error for status %d", status)
		}
	}
	c.httpClient = &http.Client{Transport: mcpRTFunc(func(r *http.Request) (*http.Response, error) {
		return nil, errors.New("dial err")
	})}
	if _, err := c.Discover(context.Background(), cfg, nil); err == nil {
		t.Fatalf("expected error on transport err")
	}

	// parseToolsPage & extractRPCResult edge cases
	if _, err := extractRPCResult(nil); err == nil {
		t.Fatalf("expected error on nil rpc resp")
	}
	if _, err := extractRPCResult(map[string]any{"error": map[string]any{"code": -1}}); err == nil {
		t.Fatalf("expected error on rpc error obj")
	}
	if _, err := extractRPCResult(map[string]any{}); err == nil {
		t.Fatalf("expected error on missing result")
	}
	var col []mcpmodel.DiscoveredMcpTool
	if _, err := parseToolsPage(map[string]any{}, &col); err == nil {
		t.Fatalf("expected error on missing tools")
	}
	if _, err := parseToolsPage(map[string]any{"tools": []any{"bad"}}, &col); err == nil {
		t.Fatalf("expected error on non-object tool")
	}
	if _, err := parseToolsPage(map[string]any{"tools": []any{map[string]any{"name": ""}}}, &col); err == nil {
		t.Fatalf("expected error on empty name")
	}
	if _, err := parseToolsPage(map[string]any{"tools": []any{map[string]any{"name": "t", "description": 123}}}, &col); err == nil {
		t.Fatalf("expected error on non-string desc")
	}
	if _, err := parseToolsPage(map[string]any{"tools": []any{map[string]any{"name": "t", "inputSchema": map[string]any{"type": "string"}}}}, &col); err == nil {
		t.Fatalf("expected error on non-object schema")
	}
	// readSSEJSONRPC EOF fallback
	if out, err := readSSEJSONRPC(strings.NewReader(`data: {"jsonrpc":"2.0","id":7,"result":{"ok":true}}`), 7); err != nil || out == nil {
		t.Fatalf("readSSEJSONRPC EOF fallback failed: %+v %v", out, err)
	}
	if _, err := readSSEJSONRPC(strings.NewReader("data: [DONE]\n\n"), 7); err == nil {
		t.Fatalf("expected error when no matching SSE id")
	}
}

func TestMcpTransportStdio(t *testing.T) {
	c := NewMcpTransportClient(config.MCPProperties{})
	// Validation errors
	if _, err := c.Discover(context.Background(), mcpmodel.StdioConfig{Command: "relative"}, nil); err == nil {
		t.Fatalf("expected error for relative command")
	}
	if _, err := c.Discover(context.Background(), mcpmodel.StdioConfig{Command: "/nonexistent/mcp-bin"}, nil); err == nil {
		t.Fatalf("expected error for missing command")
	}
	dir := t.TempDir()
	script := filepath.Join(dir, "fake_mcp.sh")
	sh := `#!/bin/sh
while IFS= read -r line; do
  case "$line" in
    *'"method":"initialize"'*)
      echo '{"jsonrpc":"2.0","id":1,"result":{"capabilities":{"tools":{}}}}'
      ;;
    *'"method":"tools/list"'*)
      echo '{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"hello","description":"say hi","inputSchema":{"type":"object"}}]}}'
      ;;
    *'"method":"tools/call"'*)
      echo '{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"world"}]}}'
      ;;
  esac
done
`
	if err := os.WriteFile(script, []byte(sh), 0o700); err != nil {
		t.Fatalf("write script: %v", err)
	}

	if _, err := c.Discover(context.Background(), mcpmodel.StdioConfig{Command: script, Cwd: "rel"}, nil); err == nil {
		t.Fatalf("expected error for relative cwd")
	}
	if _, err := c.Discover(context.Background(), mcpmodel.StdioConfig{Command: script, Cwd: dir}, map[string]string{"BAD=KEY": "1"}); err == nil {
		t.Fatalf("expected error for bad env key")
	}

	cfg := mcpmodel.StdioConfig{Command: script, Cwd: dir}
	tools, err := c.Discover(context.Background(), cfg, map[string]string{"FOO": "bar"})
	if err != nil || len(tools) != 1 || tools[0].RemoteName != "hello" {
		t.Fatalf("Discover stdio failed: %+v %v", tools, err)
	}
	res, err := c.CallTool(context.Background(), cfg, map[string]string{"FOO": "bar"}, "hello", map[string]any{"x": 1}, 5*time.Second)
	if err != nil || res["content"] == nil {
		t.Fatalf("CallTool stdio failed: %+v %v", res, err)
	}
}
