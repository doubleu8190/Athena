package llmclient

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"
)

// ChatMessage OpenAI 兼容对话消息。
type ChatMessage struct {
	Role       string     `json:"role"`
	Content    any        `json:"content,omitempty"`
	ToolCallID string     `json:"tool_call_id,omitempty"`
	ToolCalls  []ToolCall `json:"tool_calls,omitempty"`
}

// ToolDefinition OpenAI function calling 工具定义。
type ToolDefinition struct {
	Type     string             `json:"type"`
	Function ToolFunctionSchema `json:"function"`
}

// ToolFunctionSchema 函数签名。
type ToolFunctionSchema struct {
	Name        string         `json:"name"`
	Description string         `json:"description,omitempty"`
	Parameters  map[string]any `json:"parameters"`
}

// ToolCall 模型发起的单个工具调用。
type ToolCall struct {
	ID       string           `json:"id"`
	Type     string           `json:"type"`
	Function ToolCallFunction `json:"function"`
}

// ToolCallFunction 工具调用名称与 JSON 参数字符串。
type ToolCallFunction struct {
	Name      string `json:"name"`
	Arguments string `json:"arguments"`
}

// ChatRequest 请求参数。
type ChatRequest struct {
	BaseURL     string
	APIKey      string
	Model       string
	Messages    []ChatMessage
	Tools       []ToolDefinition
	Temperature *float64
	MaxTokens   int
	Timeout     time.Duration
}

// TokenUsage Token 消耗统计。
type TokenUsage struct {
	CompressionTokens int64 `json:"compression_tokens,omitempty"`
	PromptTokens      int64 `json:"prompt_tokens"`
	CompletionTokens  int64 `json:"completion_tokens"`
	TotalTokens       int64 `json:"total_tokens"`
}

// StreamDelta 流式回调增量。
type StreamDelta struct {
	TextDelta      string
	ReasoningDelta string
}

// ChatResult 完整推理结果。
type ChatResult struct {
	Content   string
	Reasoning string
	ToolCalls []ToolCall
	Usage     TokenUsage
}

// Client OpenAI 兼容 Chat Completions 客户端。
type Client struct {
	httpClient *http.Client
}

// NewClient 创建 LLM 客户端（支持传入 nil 使用默认 http.Client）。
func NewClient(httpClient *http.Client) *Client {
	if httpClient == nil {
		httpClient = &http.Client{Timeout: 120 * time.Second}
	}
	return &Client{httpClient: httpClient}
}

// StreamChat 发起流式 Chat Completions 请求并实时回调增量，返回完整聚合结果。
func (c *Client) StreamChat(ctx context.Context, req ChatRequest, onDelta func(StreamDelta)) (*ChatResult, error) {
	base := strings.TrimRight(strings.TrimSpace(req.BaseURL), "/")
	if base == "" {
		return nil, errors.New("llm_base_url_invalid")
	}

	payload := map[string]any{
		"model":    req.Model,
		"messages": req.Messages,
		"stream":   true,
		"stream_options": map[string]any{
			"include_usage": true,
		},
	}
	if len(req.Tools) > 0 {
		payload["tools"] = req.Tools
	}
	if req.Temperature != nil {
		payload["temperature"] = *req.Temperature
	}
	if req.MaxTokens > 0 {
		payload["max_tokens"] = req.MaxTokens
	}

	bodyBytes, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}

	callCtx := ctx
	if req.Timeout > 0 {
		var cancel context.CancelFunc
		callCtx, cancel = context.WithTimeout(ctx, req.Timeout)
		defer cancel()
	}

	httpReq, err := http.NewRequestWithContext(callCtx, http.MethodPost, base+"/chat/completions", bytes.NewReader(bodyBytes))
	if err != nil {
		return nil, err
	}
	httpReq.Header.Set("Content-Type", "application/json")
	httpReq.Header.Set("Accept", "text/event-stream")
	if req.APIKey != "" {
		httpReq.Header.Set("Authorization", "Bearer "+req.APIKey)
	}

	resp, err := c.httpClient.Do(httpReq)
	if err != nil {
		return nil, fmt.Errorf("llm_upstream_error: %w", err)
	}
	defer resp.Body.Close()

	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("llm_upstream_error: status=%d", resp.StatusCode)
	}

	var contentBuf strings.Builder
	var reasoningBuf strings.Builder
	toolMap := make(map[int]*ToolCall)
	maxIdx := -1
	var usage TokenUsage

	scanner := bufio.NewScanner(resp.Body)
	scanner.Buffer(make([]byte, 64*1024), 4*1024*1024)
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" || !strings.HasPrefix(line, "data:") {
			continue
		}
		data := strings.TrimSpace(strings.TrimPrefix(line, "data:"))
		if data == "[DONE]" {
			break
		}

		var chunk struct {
			Choices []struct {
				Delta struct {
					Content          string `json:"content"`
					ReasoningContent string `json:"reasoning_content"`
					ToolCalls        []struct {
						Index    int    `json:"index"`
						ID       string `json:"id"`
						Type     string `json:"type"`
						Function struct {
							Name      string `json:"name"`
							Arguments string `json:"arguments"`
						} `json:"function"`
					} `json:"tool_calls"`
				} `json:"delta"`
			} `json:"choices"`
			Usage *TokenUsage `json:"usage"`
		}
		if err := json.Unmarshal([]byte(data), &chunk); err != nil {
			continue
		}
		if chunk.Usage != nil {
			usage = *chunk.Usage
		}
		if len(chunk.Choices) == 0 {
			continue
		}
		delta := chunk.Choices[0].Delta
		if delta.Content != "" || delta.ReasoningContent != "" {
			contentBuf.WriteString(delta.Content)
			reasoningBuf.WriteString(delta.ReasoningContent)
			if onDelta != nil {
				onDelta(StreamDelta{
					TextDelta:      delta.Content,
					ReasoningDelta: delta.ReasoningContent,
				})
			}
		}
		for _, tc := range delta.ToolCalls {
			agg, ok := toolMap[tc.Index]
			if !ok {
				agg = &ToolCall{Type: "function"}
				toolMap[tc.Index] = agg
			}
			if tc.Index > maxIdx {
				maxIdx = tc.Index
			}
			if tc.ID != "" {
				agg.ID = tc.ID
			}
			if tc.Type != "" {
				agg.Type = tc.Type
			}
			if tc.Function.Name != "" {
				agg.Function.Name += tc.Function.Name
			}
			if tc.Function.Arguments != "" {
				agg.Function.Arguments += tc.Function.Arguments
			}
		}
	}
	if err := scanner.Err(); err != nil && !errors.Is(err, io.EOF) {
		return nil, fmt.Errorf("llm_stream_read_error: %w", err)
	}

	toolCalls := make([]ToolCall, 0)
	for i := 0; i <= maxIdx; i++ {
		if tc, ok := toolMap[i]; ok {
			toolCalls = append(toolCalls, *tc)
		}
	}
	return &ChatResult{
		Content:   contentBuf.String(),
		Reasoning: reasoningBuf.String(),
		ToolCalls: toolCalls,
		Usage:     usage,
	}, nil
}

// CompleteChat 发起非流式 Chat Completions 调用（用于标题生成与摘要）。
func (c *Client) CompleteChat(ctx context.Context, req ChatRequest) (*ChatResult, error) {
	base := strings.TrimRight(strings.TrimSpace(req.BaseURL), "/")
	if base == "" {
		return nil, errors.New("llm_base_url_invalid")
	}
	payload := map[string]any{
		"model":    req.Model,
		"messages": req.Messages,
		"stream":   false,
	}
	if req.Temperature != nil {
		payload["temperature"] = *req.Temperature
	}
	if req.MaxTokens > 0 {
		payload["max_tokens"] = req.MaxTokens
	}
	bodyBytes, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
	httpReq, err := http.NewRequestWithContext(ctx, http.MethodPost, base+"/chat/completions", bytes.NewReader(bodyBytes))
	if err != nil {
		return nil, err
	}
	httpReq.Header.Set("Content-Type", "application/json")
	if req.APIKey != "" {
		httpReq.Header.Set("Authorization", "Bearer "+req.APIKey)
	}

	resp, err := c.httpClient.Do(httpReq)
	if err != nil {
		return nil, fmt.Errorf("llm_upstream_error: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("llm_upstream_error: status=%d", resp.StatusCode)
	}
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 4*1024*1024))
	if err != nil {
		return nil, err
	}
	var parsed struct {
		Choices []struct {
			Message struct {
				Content string `json:"content"`
			} `json:"message"`
		} `json:"choices"`
		Usage TokenUsage `json:"usage"`
	}
	if err := json.Unmarshal(raw, &parsed); err != nil || len(parsed.Choices) == 0 {
		return nil, errors.New("llm_response_invalid")
	}
	return &ChatResult{
		Content: parsed.Choices[0].Message.Content,
		Usage:   parsed.Usage,
	}, nil
}
