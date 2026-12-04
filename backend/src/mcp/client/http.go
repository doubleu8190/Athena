package mcp

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync/atomic"
	"time"

	"athena-golang/src/common"
)

type httpClientSession struct {
	endpoint  string
	headers   map[string]string
	sessionID string
	client    *http.Client
	seq       atomic.Int64
}

func newHTTPSession(ctx context.Context, cfg ServerConfig, secrets map[string]string) (*httpClientSession, error) {
	u, err := url.Parse(strings.TrimSpace(cfg.URL))
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "mcp_request_invalid")
	}
	headers := make(map[string]string, len(cfg.Headers)+len(secrets))
	for k, v := range cfg.Headers {
		headers[k] = v
	}
	for k, v := range secrets {
		headers[k] = v
	}
	s := &httpClientSession{
		endpoint: strings.TrimSpace(cfg.URL),
		headers:  headers,
		client:   &http.Client{Timeout: 30 * time.Second},
	}
	if _, err := s.rpc(ctx, "initialize", map[string]any{
		"protocolVersion": "2024-11-05",
		"capabilities":    map[string]any{},
		"clientInfo":      map[string]string{"name": "athena-golang", "version": "0.1.0"},
	}); err != nil {
		return nil, err
	}
	return s, nil
}

func (s *httpClientSession) rpc(ctx context.Context, method string, params any) (json.RawMessage, error) {
	id := s.seq.Add(1)
	body, _ := json.Marshal(jsonRPCRequest{
		JSONRPC: "2.0",
		ID:      id,
		Method:  method,
		Params:  params,
	})
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, s.endpoint, bytes.NewReader(body))
	if err != nil {
		return nil, common.NewDomainError(http.StatusBadGateway, "mcp_discovery_failed")
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json, text/event-stream")
	for k, v := range s.headers {
		req.Header.Set(k, v)
	}
	if s.sessionID != "" {
		req.Header.Set("Mcp-Session-Id", s.sessionID)
	}

	resp, err := s.client.Do(req)
	if err != nil {
		if errors.Is(ctx.Err(), context.DeadlineExceeded) {
			return nil, common.NewDomainError(http.StatusGatewayTimeout, "mcp_discovery_timeout")
		}
		return nil, common.NewDomainError(http.StatusBadGateway, "mcp_discovery_failed")
	}
	defer resp.Body.Close()

	if sid := resp.Header.Get("Mcp-Session-Id"); sid != "" {
		s.sessionID = sid
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, common.NewDomainError(http.StatusBadGateway, "mcp_discovery_failed")
	}

	ct := strings.ToLower(resp.Header.Get("Content-Type"))
	if strings.Contains(ct, "text/event-stream") {
		scanner := bufio.NewScanner(io.LimitReader(resp.Body, 4*1024*1024))
		for scanner.Scan() {
			line := scanner.Text()
			if !strings.HasPrefix(line, "data:") {
				continue
			}
			data := strings.TrimSpace(strings.TrimPrefix(line, "data:"))
			var rpcResp jsonRPCResponse
			if err := json.Unmarshal([]byte(data), &rpcResp); err == nil && rpcResp.ID != nil && *rpcResp.ID == id {
				if rpcResp.Error != nil {
					return nil, fmt.Errorf("mcp rpc error %d: %s", rpcResp.Error.Code, rpcResp.Error.Message)
				}
				return rpcResp.Result, nil
			}
		}
		return nil, common.NewDomainError(http.StatusBadGateway, "mcp_discovery_failed")
	}

	raw, err := io.ReadAll(io.LimitReader(resp.Body, 4*1024*1024))
	if err != nil {
		return nil, common.NewDomainError(http.StatusBadGateway, "mcp_discovery_failed")
	}
	var rpcResp jsonRPCResponse
	if err := json.Unmarshal(raw, &rpcResp); err != nil {
		return nil, common.NewDomainError(http.StatusBadGateway, "mcp_discovery_failed")
	}
	if rpcResp.Error != nil {
		return nil, fmt.Errorf("mcp rpc error %d: %s", rpcResp.Error.Code, rpcResp.Error.Message)
	}
	return rpcResp.Result, nil
}

func discoverHTTPTools(ctx context.Context, cfg ServerConfig, secrets map[string]string) ([]DiscoveredTool, error) {
	sess, err := newHTTPSession(ctx, cfg, secrets)
	if err != nil {
		return nil, err
	}
	var all []DiscoveredTool
	cursor := ""
	for {
		params := map[string]any{}
		if cursor != "" {
			params["cursor"] = cursor
		}
		raw, err := sess.rpc(ctx, "tools/list", params)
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

func callHTTPTool(ctx context.Context, cfg ServerConfig, secrets map[string]string, remoteName string, args map[string]any) (*CallToolResult, error) {
	sess, err := newHTTPSession(ctx, cfg, secrets)
	if err != nil {
		return nil, err
	}
	if args == nil {
		args = map[string]any{}
	}
	raw, err := sess.rpc(ctx, "tools/call", map[string]any{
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
