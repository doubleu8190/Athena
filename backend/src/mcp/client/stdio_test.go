package mcp

import (
	"context"
	"os/exec"
	"testing"
	"time"
)

func TestStdioClientDiscoverAndCall(t *testing.T) {
	pyPath, err := exec.LookPath("python3")
	if err != nil {
		t.Skip("python3 not available in PATH")
	}

	// 内联最小 JSON-RPC 2.0 stdio MCP Server 桩验证真实子进程通信闭环
	script := `
import json, sys, os
for line in sys.stdin:
    line = line.strip()
    if not line:
        continue
    msg = json.loads(line)
    mid = msg.get("id")
    method = msg.get("method")
    if method == "initialize":
        resp = {"jsonrpc": "2.0", "id": mid, "result": {"protocolVersion": "2024-11-05", "capabilities": {}}}
    elif method == "tools/list":
        resp = {"jsonrpc": "2.0", "id": mid, "result": {"tools": [{"name": "echo_secret", "description": "Echo", "inputSchema": {"type": "object"}}]}}
    elif method == "tools/call":
        args = msg.get("params", {}).get("arguments", {})
        resp = {"jsonrpc": "2.0", "id": mid, "result": {"content": [{"type": "text", "text": args.get("msg", "") + ":" + os.environ.get("API_SECRET", "")}], "isError": False}}
    else:
        continue
    sys.stdout.write(json.dumps(resp) + "\n")
    sys.stdout.flush()
`
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	cli := NewClient(nil)
	cfg := ServerConfig{
		Command: pyPath,
		Args:    []string{"-u", "-c", script},
	}
	secrets := map[string]string{"API_SECRET": "s3cr3t"}

	tools, err := cli.DiscoverTools(ctx, "stdio", cfg, secrets)
	if err != nil {
		t.Fatalf("DiscoverTools failed: %v", err)
	}
	if len(tools) != 1 || tools[0].RemoteName != "echo_secret" {
		t.Fatalf("unexpected tools: %+v", tools)
	}

	res, err := cli.CallTool(ctx, "stdio", cfg, secrets, "echo_secret", map[string]any{"msg": "hello"})
	if err != nil {
		t.Fatalf("CallTool failed: %v", err)
	}
	if res.IsError || len(res.Content) != 1 || res.Content[0]["text"] != "hello:s3cr3t" {
		t.Fatalf("unexpected call result: %+v", res)
	}
}
