package mcp

import (
	"context"
	"encoding/json"
	"net/http"

	"athena-golang/src/common"
)

// DiscoveredTool 远端 MCP Server 发现的单个工具描述。
type DiscoveredTool struct {
	RemoteName  string         `json:"name"`
	Description string         `json:"description"`
	InputSchema map[string]any `json:"inputSchema"`
}

// CallToolResult MCP 工具执行返回。
type CallToolResult struct {
	Content []map[string]any `json:"content"`
	IsError bool             `json:"isError"`
	Raw     json.RawMessage  `json:"-"`
}

// ServerConfig MCP 连接配置（对应 mcp_servers.config_json）。
type ServerConfig struct {
	URL     string            `json:"url,omitempty"`
	Headers map[string]string `json:"headers,omitempty"`
	Command string            `json:"command,omitempty"`
	Args    []string          `json:"args,omitempty"`
	Cwd     string            `json:"cwd,omitempty"`
}

// Client 统一 MCP 传输客户端。
type Client struct {
	stdioAllowedEnvNames []string
}

// NewClient 创建 MCP 客户端。
func NewClient(stdioAllowedEnvNames []string) *Client {
	return &Client{stdioAllowedEnvNames: stdioAllowedEnvNames}
}

// DiscoverTools 按传输类型（http / stdio）发现远端工具列表。
func (c *Client) DiscoverTools(ctx context.Context, transport string, cfg ServerConfig, secrets map[string]string) ([]DiscoveredTool, error) {
	switch transport {
	case "http":
		return discoverHTTPTools(ctx, cfg, secrets)
	case "stdio":
		return discoverStdioTools(ctx, cfg, secrets, c.stdioAllowedEnvNames)
	default:
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "mcp_request_invalid")
	}
}

// CallTool 按传输类型调用远端 MCP 工具。
func (c *Client) CallTool(ctx context.Context, transport string, cfg ServerConfig, secrets map[string]string, remoteName string, args map[string]any) (*CallToolResult, error) {
	switch transport {
	case "http":
		return callHTTPTool(ctx, cfg, secrets, remoteName, args)
	case "stdio":
		return callStdioTool(ctx, cfg, secrets, c.stdioAllowedEnvNames, remoteName, args)
	default:
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "mcp_request_invalid")
	}
}
