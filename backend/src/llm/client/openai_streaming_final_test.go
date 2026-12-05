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

type llmFinalRT func(*http.Request) (*http.Response, error)

func (f llmFinalRT) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestOpenAIStreamingClientFinalBranches(t *testing.T) {
	// NewOpenAIStreamingClient(nil)
	if NewOpenAIStreamingClient(nil) == nil {
		t.Fatal("expected non-nil default client")
	}
	if (&LlmClientError{ErrorCode: "e1"}).Error() != "e1" {
		t.Fatal("Error() without message unexpected")
	}

	prof := &llmmodel.RuntimeModelProfile{
		Model:                     "gpt-4o",
		BaseURL:                   "https://api.local/v1",
		APIKey:                    "tok",
		SupportsStream:            true,
		SupportsTools:             true,
		SupportsParallelToolCalls: true,
		MaxOutputTokens:           1024,
		RequestTimeoutSeconds:     5,
		ExecutionTimeoutSeconds:   10,
	}

	// Complete: canceled, deadline, invalid JSON, missing choices, valid with usage
	for _, tc := range []struct {
		err  error
		body string
		code string
	}{
		{context.Canceled, "", "llm_cancelled"},
		{context.DeadlineExceeded, "", "llm_timeout"},
		{errors.New("net"), "", "llm_provider_error"},
		{nil, "not-json", "llm_protocol_error"},
		{nil, `{"choices":[]}`, "llm_protocol_error"},
	} {
		cli := NewOpenAIStreamingClient(&http.Client{Transport: llmFinalRT(func(*http.Request) (*http.Response, error) {
			if tc.err != nil {
				return nil, tc.err
			}
			return &http.Response{StatusCode: 200, Header: http.Header{}, Body: io.NopCloser(strings.NewReader(tc.body))}, nil
		})})
		_, err := cli.Complete(context.Background(), prof, &ChatCompletionRequest{Messages: []ChatMessage{TextMessage("user", "hi")}})
		var le *LlmClientError
		if !errors.As(err, &le) || le.ErrorCode != tc.code {
			t.Fatalf("expected %s, got %v", tc.code, err)
		}
	}

	// Complete happy path with usage
	cliOK := NewOpenAIStreamingClient(&http.Client{Transport: llmFinalRT(func(*http.Request) (*http.Response, error) {
		return &http.Response{
			StatusCode: 200,
			Header:     http.Header{"Content-Type": []string{"application/json"}},
			Body:       io.NopCloser(strings.NewReader(`{"choices":[{"finish_reason":"stop","message":{"content":"ok"}}],"usage":{"prompt_tokens":3,"completion_tokens":4,"total_tokens":7}}`)),
		}, nil
	})})
	res, err := cliOK.Complete(context.Background(), prof, &ChatCompletionRequest{Messages: []ChatMessage{TextMessage("user", "hi")}})
	if err != nil || res.Usage.TotalTokens == nil || *res.Usage.TotalTokens != 7 {
		t.Fatalf("Complete usage failed: %+v %v", res, err)
	}

	// Stream: unsupported, pre-cancelled, transport errors, SSE edge cases & listener callbacks
	noStreamProf := *prof
	noStreamProf.SupportsStream = false
	if _, err := cliOK.Stream(context.Background(), &noStreamProf, &ChatCompletionRequest{}, nil, nil); err == nil {
		t.Fatal("expected llm_capability_error")
	}
	if _, err := cliOK.Stream(context.Background(), prof, &ChatCompletionRequest{}, nil, func() bool { return true }); err == nil {
		t.Fatal("expected llm_cancelled")
	}

	// SSE with comments, empty data, reasoning field, tool call without id (call_0 fallback), usage, listener
	totSec := 5
	sseBody := strings.Join([]string{
		": keep-alive",
		"event: message",
		"data: ",
		`data: {"choices":[{"delta":{"reasoning":"think","content":"ans","tool_calls":[{"index":0,"function":{"name":"fn","arguments":"{\"a\":1}"}}]},"finish_reason":"tool_calls"}]}`,
		`data: {"usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}}`,
		"data: [DONE]",
		"",
	}, "\n")
	cliSSE := NewOpenAIStreamingClient(&http.Client{Transport: llmFinalRT(func(*http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 200, Header: http.Header{"Content-Type": []string{"text/event-stream"}}, Body: io.NopCloser(strings.NewReader(sseBody))}, nil
	})})
	gotDelta, gotReason, gotTool, gotDone := false, false, false, false
	sr, err := cliSSE.Stream(context.Background(), prof, &ChatCompletionRequest{
		Messages:            []ChatMessage{TextMessage("user", "hi")},
		Tools:               []map[string]any{{"type": "function"}},
		ToolChoice:          "auto",
		TotalTimeoutSeconds: &totSec,
	}, &StreamListener{
		OnContentDelta:   func(string) { gotDelta = true },
		OnReasoningDelta: func(string) { gotReason = true },
		OnToolCallDelta:  func(int, string, string, string) { gotTool = true },
		OnCompleted:      func(*StreamResult) { gotDone = true },
	}, nil)
	if err != nil || !gotDelta || !gotReason || !gotTool || !gotDone || len(sr.ToolCalls) != 1 || sr.ToolCalls[0].ID != "call_0" {
		t.Fatalf("Stream SSE failed: %+v %v", sr, err)
	}

	// Stream error chunks: invalid JSON, error obj, tool index out of range
	for _, body := range []string{
		"data: {bad-json}\n",
		`data: {"error":{"message":"boom"}}` + "\n",
		`data: {"choices":[{"delta":{"tool_calls":[{"index":99,"function":{"name":"x"}}]}}]}`,
	} {
		cliBad := NewOpenAIStreamingClient(&http.Client{Transport: llmFinalRT(func(*http.Request) (*http.Response, error) {
			return &http.Response{StatusCode: 200, Header: http.Header{}, Body: io.NopCloser(strings.NewReader(body))}, nil
		})})
		if _, err := cliBad.Stream(context.Background(), prof, &ChatCompletionRequest{}, nil, nil); err == nil {
			t.Fatalf("expected error for SSE body %q", body)
		}
	}
}
