package client

import (
	"context"
	"errors"
	"io"
	"net/http"
	"strings"
	"testing"

	llmmodel "athena-golang/src/llm/model"
)

type llmRTFunc func(*http.Request) (*http.Response, error)

func (f llmRTFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func llmHTTPResp(status int, body string) *http.Response {
	return &http.Response{
		StatusCode: status,
		Header:     make(http.Header),
		Body:       io.NopCloser(strings.NewReader(body)),
	}
}

func TestTokenCounter(t *testing.T) {
	tc := NewTokenCounter()
	if tc.CountTokens("", "o200k_base") != 0 {
		t.Fatalf("empty text should be 0")
	}
	if n := tc.CountTokensDefault("hello world"); n <= 0 {
		t.Fatalf("expected positive token count, got %d", n)
	}
	if n := tc.CountTokens("hello world", "cl100k_base"); n <= 0 {
		t.Fatalf("expected positive cl100k count, got %d", n)
	}
	if n := tc.CountMessageTokens("user", "hello", "o200k_base"); n <= 4 {
		t.Fatalf("expected > 4 message tokens, got %d", n)
	}
	// Fallback when codec is nil
	nilTC := &TokenCounter{}
	if n := nilTC.CountTokens("abcdef", "o200k_base"); n != 2 {
		t.Fatalf("nil codec fallback = %d, want 2", n)
	}
}

func TestOpenAIStreamingClientCompleteAndStream(t *testing.T) {
	temp := 0.2
	maxTok := 128
	timeout := 5
	runtime := &llmmodel.RuntimeModelProfile{
		ID:                        "p1",
		BaseURL:                   "https://llm.local/v1",
		Model:                     "gpt-4o",
		APIKey:                    "tok",
		SupportsStream:            true,
		SupportsTools:             true,
		SupportsParallelToolCalls: true,
		MaxOutputTokens:           512,
		RequestTimeoutSeconds:     30,
		ExecutionTimeoutSeconds:   60,
		Temperature:               &temp,
	}

	// Helpers & error formatting
	m1 := TextMessage("user", "hi")
	m2 := PartsMessage("user", []map[string]any{{"type": "text", "text": "hi"}})
	m3 := ToolResultMessage("c1", "ok")
	if m1.Role != "user" || m2.Role != "user" || m3.ToolCallID != "c1" {
		t.Fatalf("message helpers mismatch")
	}
	ce := &LlmClientError{ErrorCode: "code1", Message: "msg1", Cause: errors.New("c")}
	if ce.Error() != "code1: msg1" || ce.Unwrap() == nil {
		t.Fatalf("LlmClientError unexpected")
	}
	if (&LlmClientError{ErrorCode: "code2"}).Error() != "code2" {
		t.Fatalf("LlmClientError without msg unexpected")
	}

	// Complete success
	c := NewOpenAIStreamingClient(&http.Client{
		Transport: llmRTFunc(func(r *http.Request) (*http.Response, error) {
			return llmHTTPResp(200, `{"choices":[{"finish_reason":"stop","message":{"content":"hello!"}}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}`), nil
		}),
	})
	res, err := c.Complete(context.Background(), runtime, &ChatCompletionRequest{
		Messages:       []ChatMessage{m1},
		Tools:          []map[string]any{{"type": "function"}},
		ToolChoice:     "auto",
		MaxTokens:      &maxTok,
		Temperature:    &temp,
		TimeoutSeconds: &timeout,
	})
	if err != nil || res.Content != "hello!" || res.FinishReason != "stop" || *res.Usage.TotalTokens != 15 {
		t.Fatalf("Complete failed: %+v %v", res, err)
	}

	// Complete error branches
	for _, status := range []int{401, 429, 504, 500} {
		cErr := NewOpenAIStreamingClient(&http.Client{
			Transport: llmRTFunc(func(r *http.Request) (*http.Response, error) {
				return llmHTTPResp(status, `{"error":"x"}`), nil
			}),
		})
		if _, err := cErr.Complete(context.Background(), runtime, &ChatCompletionRequest{Messages: []ChatMessage{m1}}); err == nil {
			t.Fatalf("expected error on HTTP %d", status)
		}
	}
	cBadJSON := NewOpenAIStreamingClient(&http.Client{
		Transport: llmRTFunc(func(r *http.Request) (*http.Response, error) {
			return llmHTTPResp(200, `{bad`), nil
		}),
	})
	if _, err := cBadJSON.Complete(context.Background(), runtime, &ChatCompletionRequest{Messages: []ChatMessage{m1}}); err == nil {
		t.Fatalf("expected protocol error on bad json")
	}
	cNoChoices := NewOpenAIStreamingClient(&http.Client{
		Transport: llmRTFunc(func(r *http.Request) (*http.Response, error) {
			return llmHTTPResp(200, `{"choices":[]}`), nil
		}),
	})
	if _, err := cNoChoices.Complete(context.Background(), runtime, &ChatCompletionRequest{Messages: []ChatMessage{m1}}); err == nil {
		t.Fatalf("expected protocol error on empty choices")
	}
	for _, trErr := range []error{context.Canceled, context.DeadlineExceeded, errors.New("dial")} {
		cTr := NewOpenAIStreamingClient(&http.Client{
			Transport: llmRTFunc(func(r *http.Request) (*http.Response, error) { return nil, trErr }),
		})
		if _, err := cTr.Complete(context.Background(), runtime, &ChatCompletionRequest{Messages: []ChatMessage{m1}}); err == nil {
			t.Fatalf("expected error on transport err %v", trErr)
		}
	}

	// Stream capability & pre-cancel
	noStream := *runtime
	noStream.SupportsStream = false
	if _, err := c.Stream(context.Background(), &noStream, &ChatCompletionRequest{}, nil, nil); err == nil {
		t.Fatalf("expected capability error")
	}
	if _, err := c.Stream(context.Background(), runtime, &ChatCompletionRequest{}, nil, func() bool { return true }); err == nil {
		t.Fatalf("expected cancelled error")
	}

	// Stream happy path with content, reasoning, tool_calls, usage, [DONE]
	sse := strings.Join([]string{
		": comment",
		"event: message",
		`data: {"choices":[{"delta":{"reasoning_content":"think ","content":"Hel"}}]}`,
		`data: {"choices":[{"delta":{"reasoning":"more","content":"lo","tool_calls":[{"index":0,"id":"call_a","function":{"name":"search","arguments":"{\"q\":"}},{"index":1,"function":{"name":"calc","arguments":"{}"}}]}}]}`,
		`data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"go\"}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":12,"completion_tokens":8,"total_tokens":20}}`,
		"data: [DONE]",
		"",
	}, "\n")
	cStream := NewOpenAIStreamingClient(&http.Client{
		Transport: llmRTFunc(func(r *http.Request) (*http.Response, error) {
			return llmHTTPResp(200, sse), nil
		}),
	})
	var gotContent, gotReason string
	var gotCompleted bool
	var tcDeltas int
	sr, err := cStream.Stream(context.Background(), runtime, &ChatCompletionRequest{
		Messages:            []ChatMessage{m1},
		TotalTimeoutSeconds: &timeout,
	}, &StreamListener{
		OnContentDelta:   func(d string) { gotContent += d },
		OnReasoningDelta: func(d string) { gotReason += d },
		OnToolCallDelta:  func(int, string, string, string) { tcDeltas++ },
		OnCompleted:      func(*StreamResult) { gotCompleted = true },
	}, nil)
	if err != nil || sr.Content != "Hello" || sr.ReasoningContent != "think more" || len(sr.ToolCalls) != 2 || sr.ToolCalls[0].Arguments != `{"q":"go"}` || sr.ToolCalls[1].ID != "call_1" || !gotCompleted || tcDeltas != 3 {
		t.Fatalf("Stream failed: %+v err=%v", sr, err)
	}

	// Stream error events: provider error in chunk, invalid JSON, out-of-range tool index
	for _, badSSE := range []string{
		"data: {\"error\":{\"message\":\"boom\"}}\n",
		"data: {badjson\n",
		"data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":99}]}}]}\n",
	} {
		cBad := NewOpenAIStreamingClient(&http.Client{
			Transport: llmRTFunc(func(r *http.Request) (*http.Response, error) {
				return llmHTTPResp(200, badSSE), nil
			}),
		})
		if _, err := cBad.Stream(context.Background(), runtime, &ChatCompletionRequest{Messages: []ChatMessage{m1}}, nil, nil); err == nil {
			t.Fatalf("expected error for SSE: %s", badSSE)
		}
	}
	// Default nil httpClient constructor
	if NewOpenAIStreamingClient(nil) == nil {
		t.Fatalf("expected non-nil default client")
	}
}
