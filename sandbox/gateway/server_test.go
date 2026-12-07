package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func TestServerAuthHealthAndConcurrencyLimit(t *testing.T) {
	state := &mockDockerState{
		rawLogs: makeMuxLogFrame(2, "ok"),
	}
	dockerClient := newMockDockerClient(state)

	cfg := baseTestConfig("http://docker.mock")
	cfg.MaxConcurrency = 1
	exec := NewSandboxExecutor(cfg, dockerClient)
	handler := NewHTTPHandler(cfg, dockerClient, exec)

	// 1. Health OK
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/health", nil))
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 on health, got %d", rec.Code)
	}

	// 2. Health 503 when docker ping fails
	state.mu.Lock()
	state.pingErr = true
	state.mu.Unlock()
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/health", nil))
	if rec.Code != http.StatusServiceUnavailable {
		t.Fatalf("expected 503 on degraded health, got %d", rec.Code)
	}

	// 3. Unauthorized without valid X-Sandbox-Token
	req := httptest.NewRequest(http.MethodPost, "/v1/execute", bytes.NewBufferString(`{"runtime":"python","inline_script":"print(1)"}`))
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 without token, got %d", rec.Code)
	}

	// 4. Valid request succeeds
	req = httptest.NewRequest(http.MethodPost, "/v1/execute", bytes.NewBufferString(`{"runtime":"python","inline_script":"print(1)"}`))
	req.Header.Set("X-Sandbox-Token", "secret-token")
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 with valid token, got %d body=%s", rec.Code, rec.Body.String())
	}
	var execResp ExecuteResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &execResp); err != nil {
		t.Fatalf("decode response: %v", err)
	}
	if execResp.Output != "ok" {
		t.Fatalf("expected output ok, got %q", execResp.Output)
	}

	// 5. Concurrency saturation returns 429
	exec.sem <- struct{}{} // occupy only slot
	defer func() { <-exec.sem }()

	// Wait slightly longer than defaultConcurrencyWait (5s) would take in real test unless timed out,
	// so validate cancellation / timeout path directly or verify ErrBusy mapping via channel.
	// Using a fresh executor with pre-held semaphore and small request context check:
	state.mu.Lock()
	state.waitDelay = 0
	state.mu.Unlock()
	ctxReq := httptest.NewRequest(http.MethodPost, "/v1/execute", bytes.NewBufferString(`{"runtime":"python","inline_script":"print(1)"}`))
	ctxReq.Header.Set("X-Sandbox-Token", "secret-token")

	done := make(chan int, 1)
	go func() {
		r := httptest.NewRecorder()
		handler.ServeHTTP(r, ctxReq)
		done <- r.Code
	}()

	select {
	case code := <-done:
		if code != http.StatusTooManyRequests {
			t.Fatalf("expected 429 when semaphore saturated, got %d", code)
		}
	case <-time.After(7 * time.Second):
		t.Fatal("timed out waiting for 429 response")
	}
}
