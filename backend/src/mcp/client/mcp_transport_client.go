package client

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"mime"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync/atomic"
	"time"
	"unicode"

	"athena-golang/src/config"
	mcpmodel "athena-golang/src/mcp/model"
	"athena-golang/src/web"
)

const (
	DefaultDeadline        = 30 * time.Second
	DefaultMaxResponseSize = 2 * 1024 * 1024
	MaxDiscoveryPages      = 100
	MaxDiscoveredTools     = 200
	mcpProtocolVersion     = "2025-03-26"
)

// McpTransportClient 受控 MCP 传输与发现/调用客户端（Streamable HTTP / SSE 与 Stdio JSON-RPC 2.0）。
type McpTransportClient struct {
	stdioBaseEnv map[string]string
	httpClient   *http.Client
	deadline     time.Duration
}

func NewMcpTransportClient(props config.MCPProperties) *McpTransportClient {
	baseEnv := filterBaseEnv(props.StdioBaseEnvNames)
	hc := config.NewDefaultHTTPClient(DefaultDeadline)
	hc.CheckRedirect = func(*http.Request, []*http.Request) error {
		return http.ErrUseLastResponse
	}
	return &McpTransportClient{
		stdioBaseEnv: baseEnv,
		httpClient:   hc,
		deadline:     DefaultDeadline,
	}
}

func filterBaseEnv(rawNames string) map[string]string {
	out := map[string]string{}
	for _, part := range strings.Split(rawNames, ",") {
		name := strings.TrimSpace(part)
		if name == "" || strings.HasPrefix(name, "ATHENA_") {
			continue
		}
		if val, ok := os.LookupEnv(name); ok && !strings.ContainsRune(val, '\x00') {
			out[name] = val
		}
	}
	return out
}

func (c *McpTransportClient) Discover(ctx context.Context, cfg mcpmodel.McpServerConfig, secrets map[string]string) ([]mcpmodel.DiscoveredMcpTool, error) {
	callCtx, cancel := context.WithTimeout(ctx, c.deadline)
	defer cancel()
	switch v := cfg.(type) {
	case mcpmodel.StreamableHTTPConfig:
		return c.discoverViaHTTP(callCtx, v, secrets)
	case mcpmodel.StdioConfig:
		return c.discoverViaStdio(callCtx, v, secrets)
	default:
		return nil, web.ErrUnprocessable("mcp_transport_unsupported")
	}
}

func (c *McpTransportClient) CallTool(ctx context.Context, cfg mcpmodel.McpServerConfig, secrets map[string]string, remoteName string, arguments map[string]any, timeout time.Duration) (map[string]any, error) {
	if timeout <= 0 {
		timeout = c.deadline
	}
	callCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	if arguments == nil {
		arguments = map[string]any{}
	}
	switch v := cfg.(type) {
	case mcpmodel.StreamableHTTPConfig:
		return c.callToolViaHTTP(callCtx, v, secrets, remoteName, arguments)
	case mcpmodel.StdioConfig:
		return c.callToolViaStdio(callCtx, v, secrets, remoteName, arguments)
	default:
		return nil, web.ErrUnprocessable("mcp_transport_unsupported")
	}
}

func (c *McpTransportClient) discoverViaHTTP(ctx context.Context, cfg mcpmodel.StreamableHTTPConfig, headers map[string]string) ([]mcpmodel.DiscoveredMcpTool, error) {
	var seq atomic.Int64
	sessionID, err := c.initHTTPSession(ctx, cfg.URL, headers, &seq)
	if err != nil {
		return nil, err
	}
	var discovered []mcpmodel.DiscoveredMcpTool
	cursor := ""
	seen := map[string]bool{}
	for page := 0; page < MaxDiscoveryPages; page++ {
		params := map[string]any{}
		if cursor != "" {
			params["cursor"] = cursor
		}
		resp, _, err := c.postHTTPRPC(ctx, cfg.URL, headers, sessionID, buildRPCReq(seq.Add(1), "tools/list", params), true)
		if err != nil {
			return nil, err
		}
		result, err := extractRPCResult(resp)
		if err != nil {
			return nil, err
		}
		nextCursor, err := parseToolsPage(result, &discovered)
		if err != nil {
			return nil, err
		}
		if nextCursor == "" {
			return discovered, nil
		}
		if seen[nextCursor] {
			return nil, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_cursor_loop")
		}
		seen[nextCursor] = true
		cursor = nextCursor
	}
	return nil, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_page_limit")
}

func (c *McpTransportClient) callToolViaHTTP(ctx context.Context, cfg mcpmodel.StreamableHTTPConfig, headers map[string]string, remoteName string, args map[string]any) (map[string]any, error) {
	var seq atomic.Int64
	sessionID, err := c.initHTTPSession(ctx, cfg.URL, headers, &seq)
	if err != nil {
		return nil, err
	}
	resp, _, err := c.postHTTPRPC(ctx, cfg.URL, headers, sessionID, buildRPCReq(seq.Add(1), "tools/call", map[string]any{
		"name":      remoteName,
		"arguments": args,
	}), true)
	if err != nil {
		return nil, err
	}
	return extractRPCResult(resp)
}

func (c *McpTransportClient) initHTTPSession(ctx context.Context, endpoint string, headers map[string]string, seq *atomic.Int64) (string, error) {
	initParams := map[string]any{
		"protocolVersion": mcpProtocolVersion,
		"capabilities":    map[string]any{},
		"clientInfo":      map[string]any{"name": "athena", "version": "2.0.0"},
	}
	resp, sessionID, err := c.postHTTPRPC(ctx, endpoint, headers, "", buildRPCReq(seq.Add(1), "initialize", initParams), true)
	if err != nil {
		return "", err
	}
	res, err := extractRPCResult(resp)
	if err != nil {
		return "", err
	}
	caps, _ := res["capabilities"].(map[string]any)
	if caps == nil || caps["tools"] == nil {
		return "", web.NewDomainError(http.StatusBadGateway, "mcp_tools_capability_missing")
	}
	_, _, err = c.postHTTPRPC(ctx, endpoint, headers, sessionID, buildRPCNotif("notifications/initialized", map[string]any{}), false)
	return sessionID, err
}

func (c *McpTransportClient) postHTTPRPC(ctx context.Context, endpoint string, headers map[string]string, sessionID string, payload map[string]any, expectResp bool) (map[string]any, string, error) {
	rawBody, err := json.Marshal(payload)
	if err != nil {
		return nil, sessionID, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_protocol_failed")
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(rawBody))
	if err != nil {
		return nil, sessionID, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_protocol_failed")
	}
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json, text/event-stream")
	req.Header.Set("MCP-Protocol-Version", mcpProtocolVersion)
	req.Header.Del("Mcp-Session-Id")
	if sessionID != "" {
		req.Header.Set("Mcp-Session-Id", sessionID)
	}

	resp, err := c.httpClient.Do(req)
	if err != nil {
		if ctx.Err() == context.DeadlineExceeded {
			return nil, sessionID, web.NewDomainError(http.StatusGatewayTimeout, "mcp_discovery_timeout")
		}
		return nil, sessionID, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_protocol_failed")
	}
	defer resp.Body.Close()

	if resp.StatusCode >= 300 && resp.StatusCode < 400 {
		return nil, sessionID, web.NewDomainError(http.StatusBadGateway, "mcp_redirect_rejected")
	}
	if resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden {
		return nil, sessionID, web.NewDomainError(http.StatusBadGateway, "mcp_access_denied")
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, sessionID, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_protocol_failed")
	}
	if nextSID := strings.TrimSpace(resp.Header.Get("Mcp-Session-Id")); nextSID != "" {
		sessionID = nextSID
	}
	if !expectResp {
		return nil, sessionID, nil
	}
	ct, _, _ := mime.ParseMediaType(resp.Header.Get("Content-Type"))
	if ct == "text/event-stream" {
		parsed, err := readSSEJSONRPC(resp.Body, payload["id"].(int64))
		if err != nil {
			return nil, sessionID, err
		}
		return parsed, sessionID, nil
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, DefaultMaxResponseSize+1))
	if err != nil {
		return nil, sessionID, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_protocol_failed")
	}
	if len(data) > DefaultMaxResponseSize {
		return nil, sessionID, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_result_invalid")
	}
	var out map[string]any
	if err := json.Unmarshal(data, &out); err != nil || !matchesRPCResponse(out, payload["id"].(int64)) {
		return nil, sessionID, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_protocol_failed")
	}
	return out, sessionID, nil
}

func readSSEJSONRPC(r io.Reader, expectedID int64) (map[string]any, error) {
	scanner := bufio.NewScanner(io.LimitReader(r, DefaultMaxResponseSize))
	scanner.Buffer(make([]byte, 64*1024), DefaultMaxResponseSize)
	var dataBuf strings.Builder
	for scanner.Scan() {
		line := strings.TrimRight(scanner.Text(), "\r")
		if line == "" {
			if dataBuf.Len() > 0 {
				raw := strings.TrimSpace(dataBuf.String())
				dataBuf.Reset()
				if raw != "" && raw != "[DONE]" {
					var out map[string]any
					if err := json.Unmarshal([]byte(raw), &out); err == nil && matchesRPCResponse(out, expectedID) {
						return out, nil
					}
				}
			}
			continue
		}
		if strings.HasPrefix(line, "data:") {
			part := strings.TrimSpace(strings.TrimPrefix(line, "data:"))
			if dataBuf.Len() > 0 {
				dataBuf.WriteByte('\n')
			}
			dataBuf.WriteString(part)
		}
	}
	if dataBuf.Len() > 0 {
		raw := strings.TrimSpace(dataBuf.String())
		if raw != "" && raw != "[DONE]" {
			var out map[string]any
			if err := json.Unmarshal([]byte(raw), &out); err == nil && matchesRPCResponse(out, expectedID) {
				return out, nil
			}
		}
	}
	return nil, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_protocol_failed")
}

func (c *McpTransportClient) discoverViaStdio(ctx context.Context, cfg mcpmodel.StdioConfig, secrets map[string]string) ([]mcpmodel.DiscoveredMcpTool, error) {
	cmd, stdin, stdout, err := c.startStdioProcess(ctx, cfg, secrets)
	if err != nil {
		return nil, err
	}
	stop := context.AfterFunc(ctx, func() {
		_ = stdin.Close()
		_ = stdout.Close()
	})
	defer stop()
	defer func() {
		_ = stdin.Close()
		_ = cmd.Process.Kill()
		_ = cmd.Wait()
	}()
	reader := bufio.NewScanner(stdout)
	reader.Buffer(make([]byte, 64*1024), DefaultMaxResponseSize)
	var seq atomic.Int64
	if err := initStdioSession(stdin, reader, &seq); err != nil {
		return nil, err
	}
	var discovered []mcpmodel.DiscoveredMcpTool
	cursor := ""
	seen := map[string]bool{}
	for page := 0; page < MaxDiscoveryPages; page++ {
		params := map[string]any{}
		if cursor != "" {
			params["cursor"] = cursor
		}
		id := seq.Add(1)
		if err := writeStdioJSON(stdin, buildRPCReq(id, "tools/list", params)); err != nil {
			return nil, err
		}
		resp, err := readStdioRespForID(reader, id)
		if err != nil {
			return nil, err
		}
		res, err := extractRPCResult(resp)
		if err != nil {
			return nil, err
		}
		nextCursor, err := parseToolsPage(res, &discovered)
		if err != nil {
			return nil, err
		}
		if nextCursor == "" {
			return discovered, nil
		}
		if seen[nextCursor] {
			return nil, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_cursor_loop")
		}
		seen[nextCursor] = true
		cursor = nextCursor
	}
	return nil, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_page_limit")
}

func (c *McpTransportClient) callToolViaStdio(ctx context.Context, cfg mcpmodel.StdioConfig, secrets map[string]string, remoteName string, args map[string]any) (map[string]any, error) {
	cmd, stdin, stdout, err := c.startStdioProcess(ctx, cfg, secrets)
	if err != nil {
		return nil, err
	}
	stop := context.AfterFunc(ctx, func() {
		_ = stdin.Close()
		_ = stdout.Close()
	})
	defer stop()
	defer func() {
		_ = stdin.Close()
		_ = cmd.Process.Kill()
		_ = cmd.Wait()
	}()
	reader := bufio.NewScanner(stdout)
	reader.Buffer(make([]byte, 64*1024), DefaultMaxResponseSize)
	var seq atomic.Int64
	if err := initStdioSession(stdin, reader, &seq); err != nil {
		return nil, err
	}
	id := seq.Add(1)
	if err := writeStdioJSON(stdin, buildRPCReq(id, "tools/call", map[string]any{
		"name":      remoteName,
		"arguments": args,
	})); err != nil {
		return nil, err
	}
	resp, err := readStdioRespForID(reader, id)
	if err != nil {
		return nil, err
	}
	return extractRPCResult(resp)
}

func (c *McpTransportClient) startStdioProcess(ctx context.Context, cfg mcpmodel.StdioConfig, secrets map[string]string) (*exec.Cmd, io.WriteCloser, io.ReadCloser, error) {
	if !filepath.IsAbs(cfg.Command) {
		return nil, nil, nil, web.ErrUnprocessable("mcp_stdio_command_invalid")
	}
	if info, err := os.Stat(cfg.Command); err != nil || info.IsDir() {
		return nil, nil, nil, web.ErrUnprocessable("mcp_stdio_command_invalid")
	}
	if cfg.Cwd != "" {
		if !filepath.IsAbs(cfg.Cwd) {
			return nil, nil, nil, web.ErrUnprocessable("mcp_stdio_cwd_invalid")
		}
		if info, err := os.Stat(cfg.Cwd); err != nil || !info.IsDir() {
			return nil, nil, nil, web.ErrUnprocessable("mcp_stdio_cwd_invalid")
		}
	}
	cmd := exec.CommandContext(ctx, cfg.Command, cfg.Args...)
	if cfg.Cwd != "" {
		cmd.Dir = cfg.Cwd
	}
	envMap := make(map[string]string, len(c.stdioBaseEnv)+len(secrets))
	for k, v := range c.stdioBaseEnv {
		envMap[k] = v
	}
	for k, v := range secrets {
		if k == "" || strings.Contains(k, "=") || strings.ContainsRune(k, '\x00') || strings.ContainsRune(v, '\x00') {
			return nil, nil, nil, web.ErrUnprocessable("mcp_stdio_environment_invalid")
		}
		envMap[k] = v
	}
	envList := make([]string, 0, len(envMap))
	for k, v := range envMap {
		envList = append(envList, k+"="+v)
	}
	cmd.Env = envList
	cmd.Stderr = io.Discard
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil, nil, nil, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_protocol_failed")
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return nil, nil, nil, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_protocol_failed")
	}
	if err := cmd.Start(); err != nil {
		return nil, nil, nil, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_protocol_failed")
	}
	return cmd, stdin, stdout, nil
}

func initStdioSession(stdin io.Writer, reader *bufio.Scanner, seq *atomic.Int64) error {
	id := seq.Add(1)
	if err := writeStdioJSON(stdin, buildRPCReq(id, "initialize", map[string]any{
		"protocolVersion": mcpProtocolVersion,
		"capabilities":    map[string]any{},
		"clientInfo":      map[string]any{"name": "athena", "version": "2.0.0"},
	})); err != nil {
		return err
	}
	resp, err := readStdioRespForID(reader, id)
	if err != nil {
		return err
	}
	res, err := extractRPCResult(resp)
	if err != nil {
		return err
	}
	caps, _ := res["capabilities"].(map[string]any)
	if caps == nil || caps["tools"] == nil {
		return web.NewDomainError(http.StatusBadGateway, "mcp_tools_capability_missing")
	}
	return writeStdioJSON(stdin, buildRPCNotif("notifications/initialized", map[string]any{}))
}

func writeStdioJSON(w io.Writer, msg map[string]any) error {
	raw, err := json.Marshal(msg)
	if err != nil {
		return web.NewDomainError(http.StatusBadGateway, "mcp_discovery_protocol_failed")
	}
	_, err = fmt.Fprintf(w, "%s\n", raw)
	if err != nil {
		return web.NewDomainError(http.StatusBadGateway, "mcp_discovery_protocol_failed")
	}
	return nil
}

func readStdioRespForID(reader *bufio.Scanner, expectedID int64) (map[string]any, error) {
	for reader.Scan() {
		line := bytes.TrimSpace(reader.Bytes())
		if len(line) == 0 {
			continue
		}
		var out map[string]any
		if err := json.Unmarshal(line, &out); err != nil {
			return nil, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_protocol_failed")
		}
		if matchesRPCResponse(out, expectedID) {
			return out, nil
		}
	}
	return nil, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_protocol_failed")
}

func matchesRPCResponse(message map[string]any, expectedID int64) bool {
	id, ok := message["id"].(float64)
	return ok && id == float64(expectedID) && message["jsonrpc"] == "2.0" && message["method"] == nil
}

func buildRPCReq(id int64, method string, params map[string]any) map[string]any {
	return map[string]any{"jsonrpc": "2.0", "id": id, "method": method, "params": params}
}

func buildRPCNotif(method string, params map[string]any) map[string]any {
	return map[string]any{"jsonrpc": "2.0", "method": method, "params": params}
}

func extractRPCResult(resp map[string]any) (map[string]any, error) {
	if resp == nil {
		return nil, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_protocol_failed")
	}
	if errObj, ok := resp["error"]; ok && errObj != nil {
		return nil, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_protocol_failed")
	}
	res, ok := resp["result"].(map[string]any)
	if !ok || res == nil {
		return nil, web.NewDomainError(http.StatusBadGateway, "mcp_discovery_result_invalid")
	}
	return res, nil
}

func parseToolsPage(result map[string]any, collector *[]mcpmodel.DiscoveredMcpTool) (string, error) {
	tools, ok := result["tools"].([]any)
	if !ok {
		return "", web.NewDomainError(http.StatusBadGateway, "mcp_discovery_result_invalid")
	}
	nextCursor := ""
	if nc, ok := result["nextCursor"]; ok && nc != nil {
		s, ok := nc.(string)
		if !ok || s == "" {
			return "", web.NewDomainError(http.StatusBadGateway, "mcp_discovery_result_invalid")
		}
		nextCursor = s
	}
	if len(*collector)+len(tools) > MaxDiscoveredTools {
		return "", web.NewDomainError(http.StatusBadGateway, "mcp_discovery_tool_limit")
	}
	for _, raw := range tools {
		m, ok := raw.(map[string]any)
		if !ok {
			return "", web.NewDomainError(http.StatusBadGateway, "mcp_discovery_tool_invalid")
		}
		remoteName, ok := m["name"].(string)
		if !ok || remoteName == "" || len(remoteName) > mcpmodel.MaxRemoteNameLength || hasControl(remoteName) {
			return "", web.NewDomainError(http.StatusBadGateway, "mcp_discovery_tool_invalid")
		}
		desc := ""
		if d, ok := m["description"]; ok && d != nil {
			ds, ok := d.(string)
			if !ok {
				return "", web.NewDomainError(http.StatusBadGateway, "mcp_discovery_tool_invalid")
			}
			desc = stripControl(ds)
			if len([]rune(desc)) > mcpmodel.MaxToolDescriptionLength {
				return "", web.NewDomainError(http.StatusBadGateway, "mcp_discovery_tool_invalid")
			}
		}
		schema, ok := m["inputSchema"].(map[string]any)
		if !ok || schema == nil {
			return "", web.NewDomainError(http.StatusBadGateway, "mcp_discovery_tool_invalid")
		}
		if t, exists := schema["type"]; exists && t != "object" {
			return "", web.NewDomainError(http.StatusBadGateway, "mcp_discovery_tool_invalid")
		}
		if rawSchema, err := json.Marshal(schema); err != nil || len(rawSchema) > mcpmodel.MaxToolSchemaBytes {
			return "", web.NewDomainError(http.StatusBadGateway, "mcp_discovery_tool_invalid")
		}
		*collector = append(*collector, mcpmodel.DiscoveredMcpTool{
			RemoteName:  remoteName,
			Description: desc,
			InputSchema: schema,
		})
	}
	return nextCursor, nil
}

func hasControl(s string) bool {
	for _, r := range s {
		if unicode.IsControl(r) {
			return true
		}
	}
	return false
}

func stripControl(s string) string {
	var sb strings.Builder
	for _, r := range s {
		if !unicode.IsControl(r) {
			sb.WriteRune(r)
		}
	}
	return sb.String()
}
