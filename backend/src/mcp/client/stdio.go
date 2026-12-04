package mcp

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync/atomic"

	"athena-golang/src/common"
)

type jsonRPCRequest struct {
	JSONRPC string `json:"jsonrpc"`
	ID      int64  `json:"id,omitempty"`
	Method  string `json:"method"`
	Params  any    `json:"params,omitempty"`
}

type jsonRPCResponse struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      *int64          `json:"id,omitempty"`
	Result  json.RawMessage `json:"result,omitempty"`
	Error   *struct {
		Code    int    `json:"code"`
		Message string `json:"message"`
	} `json:"error,omitempty"`
}

type stdioSession struct {
	cmd    *exec.Cmd
	stdin  io.WriteCloser
	reader *bufio.Reader
	seq    atomic.Int64
}

func openStdioSession(ctx context.Context, cfg ServerConfig, secrets map[string]string, allowedHostEnv []string) (*stdioSession, error) {
	if !filepath.IsAbs(cfg.Command) {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "mcp_request_invalid")
	}
	if cfg.Cwd != "" && !filepath.IsAbs(cfg.Cwd) {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "mcp_request_invalid")
	}

	cmd := exec.CommandContext(ctx, cfg.Command, cfg.Args...)
	if cfg.Cwd != "" {
		cmd.Dir = cfg.Cwd
	}

	// 严格按白名单透传宿主环境变量，再注入解密后的 secrets。
	envMap := make(map[string]string)
	for _, name := range allowedHostEnv {
		if v, ok := os.LookupEnv(name); ok {
			envMap[name] = v
		}
	}
	for k, v := range secrets {
		envMap[k] = v
	}
	envList := make([]string, 0, len(envMap))
	for k, v := range envMap {
		envList = append(envList, k+"="+v)
	}
	cmd.Env = envList

	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil, common.NewDomainError(http.StatusBadGateway, "mcp_discovery_failed")
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		_ = stdin.Close()
		return nil, common.NewDomainError(http.StatusBadGateway, "mcp_discovery_failed")
	}
	if err := cmd.Start(); err != nil {
		_ = stdin.Close()
		return nil, common.NewDomainError(http.StatusBadGateway, "mcp_discovery_failed")
	}

	sess := &stdioSession{
		cmd:    cmd,
		stdin:  stdin,
		reader: bufio.NewReaderSize(stdout, 1024*1024),
	}
	if err := sess.initialize(ctx); err != nil {
		sess.close()
		return nil, err
	}
	return sess, nil
}

func (s *stdioSession) close() {
	if s.stdin != nil {
		_ = s.stdin.Close()
	}
	if s.cmd != nil && s.cmd.Process != nil {
		_ = s.cmd.Process.Kill()
		_ = s.cmd.Wait()
	}
}

func (s *stdioSession) call(ctx context.Context, method string, params any) (json.RawMessage, error) {
	id := s.seq.Add(1)
	req := jsonRPCRequest{
		JSONRPC: "2.0",
		ID:      id,
		Method:  method,
		Params:  params,
	}
	payload, err := json.Marshal(req)
	if err != nil {
		return nil, err
	}
	payload = append(payload, '\n')
	if _, err := s.stdin.Write(payload); err != nil {
		if errors.Is(ctx.Err(), context.DeadlineExceeded) {
			return nil, common.NewDomainError(http.StatusGatewayTimeout, "mcp_discovery_timeout")
		}
		return nil, common.NewDomainError(http.StatusBadGateway, "mcp_discovery_failed")
	}

	type readRes struct {
		line []byte
		err  error
	}
	ch := make(chan readRes, 1)
	go func() {
		for {
			line, err := s.reader.ReadBytes('\n')
			if err != nil {
				ch <- readRes{err: err}
				return
			}
			trimmed := strings.TrimSpace(string(line))
			if trimmed == "" {
				continue
			}
			var msg jsonRPCResponse
			if uErr := json.Unmarshal([]byte(trimmed), &msg); uErr != nil {
				continue
			}
			// 跳过无 ID 的服务端通知，匹配当前请求 ID
			if msg.ID == nil || *msg.ID != id {
				continue
			}
			ch <- readRes{line: []byte(trimmed)}
			return
		}
	}()

	select {
	case <-ctx.Done():
		return nil, common.NewDomainError(http.StatusGatewayTimeout, "mcp_discovery_timeout")
	case r := <-ch:
		if r.err != nil {
			return nil, common.NewDomainError(http.StatusBadGateway, "mcp_discovery_failed")
		}
		var resp jsonRPCResponse
		if err := json.Unmarshal(r.line, &resp); err != nil {
			return nil, common.NewDomainError(http.StatusBadGateway, "mcp_discovery_failed")
		}
		if resp.Error != nil {
			return nil, fmt.Errorf("mcp rpc error %d: %s", resp.Error.Code, resp.Error.Message)
		}
		return resp.Result, nil
	}
}

func (s *stdioSession) notify(method string, params any) error {
	req := jsonRPCRequest{
		JSONRPC: "2.0",
		Method:  method,
		Params:  params,
	}
	payload, err := json.Marshal(req)
	if err != nil {
		return err
	}
	_, err = s.stdin.Write(append(payload, '\n'))
	return err
}

func (s *stdioSession) initialize(ctx context.Context) error {
	_, err := s.call(ctx, "initialize", map[string]any{
		"protocolVersion": "2024-11-05",
		"capabilities":    map[string]any{},
		"clientInfo": map[string]string{
			"name":    "athena-golang",
			"version": "0.1.0",
		},
	})
	if err != nil {
		return err
	}
	return s.notify("notifications/initialized", map[string]any{})
}

func discoverStdioTools(ctx context.Context, cfg ServerConfig, secrets map[string]string, allowedHostEnv []string) ([]DiscoveredTool, error) {
	sess, err := openStdioSession(ctx, cfg, secrets, allowedHostEnv)
	if err != nil {
		return nil, err
	}
	defer sess.close()

	var all []DiscoveredTool
	cursor := ""
	for {
		params := map[string]any{}
		if cursor != "" {
			params["cursor"] = cursor
		}
		raw, err := sess.call(ctx, "tools/list", params)
		if err != nil {
			return nil, err
		}
		var page struct {
			Tools      []DiscoveredTool `json:"tools"`
			NextCursor string           `json:"nextCursor"`
		}
		if err := json.Unmarshal(raw, &page); err != nil {
			return nil, common.NewDomainError(http.StatusBadGateway, "mcp_discovery_failed")
		}
		all = append(all, page.Tools...)
		if page.NextCursor == "" {
			break
		}
		cursor = page.NextCursor
	}
	return all, nil
}

func callStdioTool(ctx context.Context, cfg ServerConfig, secrets map[string]string, allowedHostEnv []string, remoteName string, args map[string]any) (*CallToolResult, error) {
	sess, err := openStdioSession(ctx, cfg, secrets, allowedHostEnv)
	if err != nil {
		return nil, err
	}
	defer sess.close()

	if args == nil {
		args = map[string]any{}
	}
	raw, err := sess.call(ctx, "tools/call", map[string]any{
		"name":      remoteName,
		"arguments": args,
	})
	if err != nil {
		return nil, err
	}
	var out CallToolResult
	if err := json.Unmarshal(raw, &out); err != nil {
		return nil, common.NewDomainError(http.StatusBadGateway, "mcp_call_failed")
	}
	out.Raw = raw
	return &out, nil
}
