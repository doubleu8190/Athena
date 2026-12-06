package client

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"athena-golang/src/config"
	llmmodel "athena-golang/src/llm/model"
)

const (
	MaxStreamChunks         = 65536
	MaxToolCalls            = 8
	MaxToolArgumentBytes    = 64 * 1024
	MaxEventBytes           = 1024 * 1024
	MaxAccumulatedTextChars = 2 * 1024 * 1024
)

type ChatMessage struct {
	Role       string           `json:"role"`
	Content    any              `json:"content"`
	ToolCallID string           `json:"tool_call_id,omitempty"`
	ToolCalls  []map[string]any `json:"tool_calls,omitempty"`
}

func TextMessage(role, text string) ChatMessage {
	return ChatMessage{Role: role, Content: text}
}

func PartsMessage(role string, parts []map[string]any) ChatMessage {
	return ChatMessage{Role: role, Content: parts}
}

func ToolResultMessage(toolCallID, content string) ChatMessage {
	return ChatMessage{Role: "tool", Content: content, ToolCallID: toolCallID}
}

type ChatCompletionRequest struct {
	Messages            []ChatMessage
	Tools               []map[string]any
	ToolChoice          string
	MaxTokens           *int
	Temperature         *float64
	TimeoutSeconds      *int
	TotalTimeoutSeconds *int
	IdleTimeout         time.Duration
}

type UsageInfo struct {
	InputTokens  *int
	OutputTokens *int
	TotalTokens  *int
}

type MergedToolCall struct {
	ID        string
	Name      string
	Arguments string
}

type StreamResult struct {
	Content          string
	ReasoningContent string
	ToolCalls        []MergedToolCall
	FinishReason     string
	Usage            UsageInfo
}

type CompleteResult struct {
	Content      string
	FinishReason string
	Usage        UsageInfo
}

type StreamListener struct {
	OnContentDelta   func(delta string)
	OnReasoningDelta func(delta string)
	OnToolCallDelta  func(index int, callID, nameDelta, argumentsDelta string)
	OnCompleted      func(result *StreamResult)
}

type LlmClientError struct {
	ErrorCode  string
	StatusCode int
	Message    string
	Cause      error
}

func (e *LlmClientError) Error() string {
	if e.Message != "" {
		return e.ErrorCode + ": " + e.Message
	}
	return e.ErrorCode
}

func (e *LlmClientError) Unwrap() error { return e.Cause }

// OpenAIStreamingClient 对应 OpenAiStreamingClient.java，支持 OpenAI 兼容 Chat Completions 流式与非流式调用。
type OpenAIStreamingClient struct {
	httpClient *http.Client
}

func NewOpenAIStreamingClient(httpClient *http.Client) *OpenAIStreamingClient {
	if httpClient == nil {
		httpClient = config.NewStreamingHTTPClient()
	}
	cp := *httpClient
	cp.CheckRedirect = func(*http.Request, []*http.Request) error {
		return http.ErrUseLastResponse
	}
	return &OpenAIStreamingClient{httpClient: &cp}
}

func (c *OpenAIStreamingClient) Complete(
	ctx context.Context,
	runtime *llmmodel.RuntimeModelProfile,
	req *ChatCompletionRequest,
) (*CompleteResult, error) {
	timeoutSec := resolveCompleteTimeoutSeconds(runtime, req)
	callCtx, cancel := context.WithTimeout(ctx, time.Duration(timeoutSec)*time.Second)
	defer cancel()

	httpReq, err := buildPostRequest(callCtx, runtime, req, false, "application/json")
	if err != nil {
		return nil, err
	}
	resp, err := c.httpClient.Do(httpReq)
	if err != nil {
		if errors.Is(err, context.Canceled) {
			return nil, &LlmClientError{ErrorCode: "llm_cancelled", Message: "LLM request cancelled", Cause: err}
		}
		if errors.Is(err, context.DeadlineExceeded) {
			return nil, &LlmClientError{ErrorCode: "llm_timeout", Message: "LLM request timed out", Cause: err}
		}
		return nil, &LlmClientError{ErrorCode: "llm_provider_error", Message: "LLM transport error", Cause: err}
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, mapHTTPError(resp.StatusCode)
	}
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 4*1024*1024))
	if err != nil {
		return nil, &LlmClientError{ErrorCode: "llm_provider_error", Message: "Failed reading body", Cause: err}
	}
	var root map[string]any
	if err := json.Unmarshal(raw, &root); err != nil {
		return nil, &LlmClientError{ErrorCode: "llm_protocol_error", Message: "Invalid LLM response JSON", Cause: err}
	}
	choices, _ := root["choices"].([]any)
	if len(choices) == 0 {
		return nil, &LlmClientError{ErrorCode: "llm_protocol_error", Message: "Missing choices in response"}
	}
	first, _ := choices[0].(map[string]any)
	finishReason, _ := first["finish_reason"].(string)
	msg, _ := first["message"].(map[string]any)
	content, _ := msg["content"].(string)
	usage := parseUsageMap(root["usage"])
	return &CompleteResult{
		Content:      content,
		FinishReason: finishReason,
		Usage:        usage,
	}, nil
}

func (c *OpenAIStreamingClient) Stream(
	ctx context.Context,
	runtime *llmmodel.RuntimeModelProfile,
	req *ChatCompletionRequest,
	listener *StreamListener,
	cancelCheck func() bool,
) (*StreamResult, error) {
	if !runtime.SupportsStream {
		return nil, &LlmClientError{ErrorCode: "llm_capability_error", Message: "Model profile does not support streaming"}
	}
	if cancelCheck != nil && cancelCheck() {
		return nil, &LlmClientError{ErrorCode: "llm_cancelled", Message: "LLM stream cancelled"}
	}

	totalTimeout, idleTimeout := resolveStreamTimeouts(runtime, req)

	streamCtx, cancel := context.WithTimeout(ctx, totalTimeout)
	defer cancel()

	var idleTimedOut atomic.Bool
	var bodyMu sync.Mutex
	var activeBody io.Closer
	idleTimer := time.AfterFunc(idleTimeout, func() {
		idleTimedOut.Store(true)
		cancel()
		bodyMu.Lock()
		if activeBody != nil {
			_ = activeBody.Close()
		}
		bodyMu.Unlock()
	})
	defer idleTimer.Stop()

	httpReq, err := buildPostRequest(streamCtx, runtime, req, true, "text/event-stream")
	if err != nil {
		return nil, err
	}
	resp, err := c.httpClient.Do(httpReq)
	if err != nil {
		if idleTimedOut.Load() || errors.Is(err, context.DeadlineExceeded) || errors.Is(streamCtx.Err(), context.DeadlineExceeded) {
			return nil, &LlmClientError{ErrorCode: "llm_timeout", Message: "LLM stream timed out", Cause: err}
		}
		if errors.Is(err, context.Canceled) || errors.Is(streamCtx.Err(), context.Canceled) {
			return nil, &LlmClientError{ErrorCode: "llm_cancelled", Message: "LLM stream cancelled", Cause: err}
		}
		return nil, &LlmClientError{ErrorCode: "llm_provider_error", Message: "LLM stream transport error", Cause: err}
	}
	bodyMu.Lock()
	activeBody = resp.Body
	bodyMu.Unlock()
	defer func() {
		bodyMu.Lock()
		activeBody = nil
		bodyMu.Unlock()
		_ = resp.Body.Close()
	}()
	if idleTimedOut.Load() {
		return nil, &LlmClientError{ErrorCode: "llm_timeout", Message: "LLM stream timed out", Cause: context.DeadlineExceeded}
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, mapHTTPError(resp.StatusCode)
	}
	idleTimer.Reset(idleTimeout)

	var contentBuf, reasoningBuf strings.Builder
	type toolAcc struct {
		callID   string
		name     string
		args     strings.Builder
		argBytes int
	}
	toolMap := map[int]*toolAcc{}
	var finishReason string
	var usage UsageInfo
	chunks := 0

	scanner := bufio.NewScanner(resp.Body)
	scanner.Buffer(make([]byte, 64*1024), MaxEventBytes+1024)
	for scanner.Scan() {
		idleTimer.Reset(idleTimeout)
		if cancelCheck != nil && cancelCheck() {
			return nil, &LlmClientError{ErrorCode: "llm_cancelled", Message: "LLM stream cancelled"}
		}
		line := strings.TrimSpace(scanner.Text())
		if line == "" || strings.HasPrefix(line, ":") {
			continue
		}
		if !strings.HasPrefix(line, "data:") {
			continue
		}
		eventData := strings.TrimSpace(strings.TrimPrefix(line, "data:"))
		if eventData == "" {
			continue
		}
		if len(eventData) > MaxEventBytes {
			return nil, &LlmClientError{ErrorCode: "llm_protocol_error", Message: "SSE event exceeds limit"}
		}
		if eventData == "[DONE]" {
			break
		}
		chunks++
		if chunks > MaxStreamChunks {
			return nil, &LlmClientError{ErrorCode: "llm_protocol_error", Message: "Too many stream chunks"}
		}
		var chunk map[string]any
		if err := json.Unmarshal([]byte(eventData), &chunk); err != nil {
			return nil, &LlmClientError{ErrorCode: "llm_protocol_error", Message: "Invalid SSE chunk JSON", Cause: err}
		}
		if errObj, ok := chunk["error"]; ok && errObj != nil {
			return nil, &LlmClientError{ErrorCode: "llm_provider_error", Message: "Provider error in stream"}
		}
		if u, ok := chunk["usage"]; ok && u != nil {
			usage = parseUsageMap(u)
		}
		if choices, ok := chunk["choices"].([]any); ok && len(choices) > 0 {
			if choice, ok := choices[0].(map[string]any); ok {
				if fr, ok := choice["finish_reason"].(string); ok && fr != "" {
					finishReason = fr
				}
				if delta, ok := choice["delta"].(map[string]any); ok {
					if cd, ok := delta["content"].(string); ok && cd != "" {
						contentBuf.WriteString(cd)
						if listener != nil && listener.OnContentDelta != nil {
							listener.OnContentDelta(cd)
						}
					}
					rd := ""
					if v, ok := delta["reasoning_content"].(string); ok && v != "" {
						rd = v
					} else if v, ok := delta["reasoning"].(string); ok && v != "" {
						rd = v
					}
					if rd != "" {
						reasoningBuf.WriteString(rd)
						if listener != nil && listener.OnReasoningDelta != nil {
							listener.OnReasoningDelta(rd)
						}
					}
					if tcs, ok := delta["tool_calls"].([]any); ok {
						for _, rawTC := range tcs {
							tc, ok := rawTC.(map[string]any)
							if !ok {
								continue
							}
							idx := 0
							if f, ok := tc["index"].(float64); ok {
								idx = int(f)
							}
							if idx < 0 || idx >= MaxToolCalls {
								return nil, &LlmClientError{ErrorCode: "llm_protocol_error", Message: "Tool call index out of range"}
							}
							acc, exists := toolMap[idx]
							if !exists {
								acc = &toolAcc{}
								toolMap[idx] = acc
							}
							if idPart, ok := tc["id"].(string); ok && idPart != "" {
								acc.callID = idPart
							}
							var namePart, argsPart string
							if fn, ok := tc["function"].(map[string]any); ok {
								if np, ok := fn["name"].(string); ok && np != "" {
									namePart = np
									acc.name += np
								}
								if ap, ok := fn["arguments"].(string); ok && ap != "" {
									argsPart = ap
									acc.argBytes += len(ap)
									if acc.argBytes > MaxToolArgumentBytes {
										return nil, &LlmClientError{ErrorCode: "llm_protocol_error", Message: "Tool arguments exceed limit"}
									}
									acc.args.WriteString(ap)
								}
							}
							if listener != nil && listener.OnToolCallDelta != nil {
								listener.OnToolCallDelta(idx, acc.callID, namePart, argsPart)
							}
						}
					}
				}
			}
		}
		if contentBuf.Len()+reasoningBuf.Len() > MaxAccumulatedTextChars {
			return nil, &LlmClientError{ErrorCode: "llm_protocol_error", Message: "Accumulated stream text exceeds limit"}
		}
	}
	if err := scanner.Err(); err != nil {
		if idleTimedOut.Load() || errors.Is(streamCtx.Err(), context.DeadlineExceeded) {
			return nil, &LlmClientError{ErrorCode: "llm_timeout", Message: "LLM stream timed out", Cause: err}
		}
		if errors.Is(streamCtx.Err(), context.Canceled) {
			return nil, &LlmClientError{ErrorCode: "llm_cancelled", Message: "LLM stream cancelled", Cause: err}
		}
		return nil, &LlmClientError{ErrorCode: "llm_provider_error", Message: "LLM stream read error", Cause: err}
	}
	if idleTimedOut.Load() {
		return nil, &LlmClientError{ErrorCode: "llm_timeout", Message: "LLM stream timed out", Cause: context.DeadlineExceeded}
	}

	indices := make([]int, 0, len(toolMap))
	for idx := range toolMap {
		indices = append(indices, idx)
	}
	sort.Ints(indices)
	merged := make([]MergedToolCall, 0, len(indices))
	for _, idx := range indices {
		acc := toolMap[idx]
		cid := strings.TrimSpace(acc.callID)
		if cid == "" {
			cid = fmt.Sprintf("call_%d", idx)
		}
		merged = append(merged, MergedToolCall{
			ID:        cid,
			Name:      acc.name,
			Arguments: acc.args.String(),
		})
	}
	result := &StreamResult{
		Content:          contentBuf.String(),
		ReasoningContent: reasoningBuf.String(),
		ToolCalls:        merged,
		FinishReason:     finishReason,
		Usage:            usage,
	}
	if listener != nil && listener.OnCompleted != nil {
		listener.OnCompleted(result)
	}
	return result, nil
}

func buildPostRequest(
	ctx context.Context,
	runtime *llmmodel.RuntimeModelProfile,
	req *ChatCompletionRequest,
	stream bool,
	accept string,
) (*http.Request, error) {
	body := map[string]any{
		"model":    runtime.Model,
		"stream":   stream,
		"messages": req.Messages,
	}
	if stream {
		body["stream_options"] = map[string]any{"include_usage": true}
	}
	maxTokens := runtime.MaxOutputTokens
	if req.MaxTokens != nil && *req.MaxTokens > 0 {
		maxTokens = min(*req.MaxTokens, runtime.MaxOutputTokens)
	}
	body["max_tokens"] = maxTokens

	temp := runtime.Temperature
	if req.Temperature != nil {
		temp = req.Temperature
	}
	if temp != nil {
		body["temperature"] = *temp
	}
	if len(req.Tools) > 0 && runtime.SupportsTools {
		body["tools"] = req.Tools
		if req.ToolChoice != "" {
			body["tool_choice"] = req.ToolChoice
		}
		if runtime.SupportsParallelToolCalls {
			body["parallel_tool_calls"] = true
		}
	}
	raw, err := json.Marshal(body)
	if err != nil {
		return nil, &LlmClientError{ErrorCode: "llm_request_invalid", Message: "Failed to serialize request", Cause: err}
	}
	endpoint := strings.TrimRight(runtime.BaseURL, "/") + "/chat/completions"
	httpReq, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(raw))
	if err != nil {
		return nil, &LlmClientError{ErrorCode: "llm_request_invalid", Message: "Invalid request URL", Cause: err}
	}
	httpReq.Header.Set("Authorization", "Bearer "+runtime.APIKey)
	httpReq.Header.Set("Content-Type", "application/json")
	httpReq.Header.Set("Accept", accept)
	return httpReq, nil
}

func resolveCompleteTimeoutSeconds(runtime *llmmodel.RuntimeModelProfile, req *ChatCompletionRequest) int {
	capSec := max(1, runtime.RequestTimeoutSeconds)
	if req.TimeoutSeconds == nil || *req.TimeoutSeconds <= 0 {
		return capSec
	}
	return max(1, min(*req.TimeoutSeconds, capSec))
}

func resolveStreamTimeouts(runtime *llmmodel.RuntimeModelProfile, req *ChatCompletionRequest) (time.Duration, time.Duration) {
	profileTotalCap := max(runtime.RequestTimeoutSeconds, runtime.ExecutionTimeoutSeconds)
	totalTimeoutSec := profileTotalCap
	if req.TotalTimeoutSeconds != nil && *req.TotalTimeoutSeconds > 0 {
		totalTimeoutSec = min(*req.TotalTimeoutSeconds, profileTotalCap)
	} else if req.TimeoutSeconds != nil && *req.TimeoutSeconds > 0 {
		totalTimeoutSec = min(*req.TimeoutSeconds, profileTotalCap)
	}
	totalTimeoutSec = max(1, totalTimeoutSec)
	totalTimeout := time.Duration(totalTimeoutSec) * time.Second

	idleTimeoutSec := totalTimeoutSec
	if runtime.RequestTimeoutSeconds > 0 {
		idleTimeoutSec = min(runtime.RequestTimeoutSeconds, totalTimeoutSec)
	}
	if req.TimeoutSeconds != nil && *req.TimeoutSeconds > 0 {
		idleTimeoutSec = min(*req.TimeoutSeconds, idleTimeoutSec)
	}
	idleTimeoutSec = max(1, idleTimeoutSec)
	idleTimeout := time.Duration(idleTimeoutSec) * time.Second
	if req.IdleTimeout > 0 && req.IdleTimeout < totalTimeout {
		idleTimeout = req.IdleTimeout
	}
	return totalTimeout, idleTimeout
}

func mapHTTPError(status int) *LlmClientError {
	switch status {
	case http.StatusUnauthorized, http.StatusForbidden:
		return &LlmClientError{ErrorCode: "llm_auth_failed", StatusCode: status, Message: "Provider auth failed"}
	case http.StatusTooManyRequests:
		return &LlmClientError{ErrorCode: "llm_rate_limited", StatusCode: status, Message: "Provider rate limited"}
	case http.StatusRequestTimeout, http.StatusGatewayTimeout:
		return &LlmClientError{ErrorCode: "llm_timeout", StatusCode: status, Message: "Provider timeout"}
	default:
		return &LlmClientError{ErrorCode: "llm_provider_error", StatusCode: status, Message: fmt.Sprintf("Provider HTTP %d", status)}
	}
}

func parseUsageMap(v any) UsageInfo {
	m, ok := v.(map[string]any)
	if !ok || m == nil {
		return UsageInfo{}
	}
	toIntPtr := func(key string) *int {
		if f, ok := m[key].(float64); ok {
			i := int(f)
			return &i
		}
		return nil
	}
	return UsageInfo{
		InputTokens:  toIntPtr("prompt_tokens"),
		OutputTokens: toIntPtr("completion_tokens"),
		TotalTokens:  toIntPtr("total_tokens"),
	}
}
