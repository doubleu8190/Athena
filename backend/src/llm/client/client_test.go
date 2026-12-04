package llmclient

import (
	"bytes"
	"context"
	"io"
	"net/http"
	"strings"
	"testing"
)

type roundTripFunc func(*http.Request) (*http.Response, error)

func (f roundTripFunc) RoundTrip(r *http.Request) (*http.Response, error) {
	return f(r)
}

func TestStreamChatTextAndToolCalls(t *testing.T) {
	sseBody := strings.Join([]string{
		`data: {"choices":[{"delta":{"content":"你好"}}]}`,
		``,
		`data: {"choices":[{"delta":{"content":"，Athena"}}]}`,
		``,
		`data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"search_knowledge","arguments":"{\"query\":"}}]}}]}`,
		``,
		`data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"差旅规范\"}"}}]}}]}`,
		``,
		`data: {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}`,
		``,
		`data: [DONE]`,
		``,
	}, "\n")

	cli := NewClient(&http.Client{
		Transport: roundTripFunc(func(r *http.Request) (*http.Response, error) {
			return &http.Response{
				StatusCode: http.StatusOK,
				Header:     http.Header{"Content-Type": []string{"text/event-stream"}},
				Body:       io.NopCloser(bytes.NewBufferString(sseBody)),
			}, nil
		}),
	})

	var streamed strings.Builder
	res, err := cli.StreamChat(context.Background(), ChatRequest{
		BaseURL: "https://llm.mock.local/v1",
		APIKey:  "sk-test",
		Model:   "gpt-4o",
		Messages: []ChatMessage{
			{Role: "user", Content: "查一下差旅规范"},
		},
	}, func(d StreamDelta) {
		streamed.WriteString(d.TextDelta)
	})
	if err != nil {
		t.Fatalf("StreamChat failed: %v", err)
	}
	if streamed.String() != "你好，Athena" || res.Content != "你好，Athena" {
		t.Fatalf("unexpected content: %q", res.Content)
	}
	if len(res.ToolCalls) != 1 || res.ToolCalls[0].Function.Name != "search_knowledge" || res.ToolCalls[0].Function.Arguments != `{"query":"差旅规范"}` {
		t.Fatalf("unexpected tool calls: %+v", res.ToolCalls)
	}
	if res.Usage.TotalTokens != 15 {
		t.Fatalf("unexpected usage: %+v", res.Usage)
	}
}
