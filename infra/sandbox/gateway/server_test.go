package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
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

func TestServerAdmissionRejects50BurstBeforeReadingBody(t *testing.T) {
	state := &mockDockerState{
		rawLogs:   makeMuxLogFrame(2, "ok"),
		waitDelay: 40 * time.Millisecond,
	}
	dockerClient := newMockDockerClient(state)

	cfg := baseTestConfig("http://docker.mock")
	cfg.MaxConcurrency = 2
	cfg.MaxInflightRequests = 4
	cfg.MaxInflightBytes = 4 * 1024 * 1024 // 4 MiB inflight cap
	exec := NewSandboxExecutor(cfg, dockerClient)
	handler := NewHTTPHandler(cfg, dockerClient, exec)

	// Build a ~1.5 MiB valid JSON payload using InputFiles so admitted requests enter waitDelay
	rawInput := bytes.Repeat([]byte("a"), 1100*1024)
	payloadBytes, _ := json.Marshal(ExecuteRequest{
		Runtime:      "python",
		InlineScript: "print(1)",
		InputFiles: []InputFile{
			{Filename: "big.txt", ContentBase64: base64.StdEncoding.EncodeToString(rawInput)},
		},
	})
	const totalRequests = 50
	var okOr400 atomic.Int32
	var rejected429 atomic.Int32
	var wg sync.WaitGroup
	wg.Add(totalRequests)
	for i := 0; i < totalRequests; i++ {
		go func() {
			defer wg.Done()
			req := httptest.NewRequest(http.MethodPost, "/v1/execute", bytes.NewReader(payloadBytes))
			req.ContentLength = int64(len(payloadBytes))
			req.Header.Set("X-Sandbox-Token", "secret-token")
			rec := httptest.NewRecorder()
			handler.ServeHTTP(rec, req)
			if rec.Code == http.StatusTooManyRequests {
				rejected429.Add(1)
			} else {
				okOr400.Add(1)
			}
		}()
	}
	wg.Wait()

	if rejected429.Load() == 0 {
		t.Fatalf("expected some of the 50 burst requests to be rejected with 429, got 0")
	}

	inflightReq, inflightBytes, peakReq, peakBytes := exec.Admission().Snapshot()
	if inflightReq != 0 || inflightBytes != 0 {
		t.Fatalf("expected inflight counters to return to 0, got req=%d bytes=%d", inflightReq, inflightBytes)
	}
	if peakReq > cfg.MaxInflightRequests {
		t.Fatalf("peak inflight requests %d exceeded budget %d", peakReq, cfg.MaxInflightRequests)
	}
	if peakBytes > cfg.MaxInflightBytes {
		t.Fatalf("peak inflight bytes %d exceeded budget %d", peakBytes, cfg.MaxInflightBytes)
	}
}

func TestServerChunkedBodyExceedingInflightBudgetReturns429(t *testing.T) {
	state := &mockDockerState{rawLogs: makeMuxLogFrame(2, "ok")}
	dockerClient := newMockDockerClient(state)

	cfg := baseTestConfig("http://docker.mock")
	cfg.MaxInflightRequests = 4
	cfg.MaxInflightBytes = 512 * 1024 // 512 KiB
	exec := NewSandboxExecutor(cfg, dockerClient)
	handler := NewHTTPHandler(cfg, dockerClient, exec)

	largeBody := []byte(`{"runtime":"python","inline_script":"` + strings.Repeat("a", 700*1024) + `"}`)
	req := httptest.NewRequest(http.MethodPost, "/v1/execute", io.NopCloser(bytes.NewReader(largeBody)))
	req.ContentLength = -1 // simulate chunked encoding
	req.Header.Set("X-Sandbox-Token", "secret-token")
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)

	if rec.Code != http.StatusTooManyRequests {
		t.Fatalf("expected 429 for chunked body exceeding inflight budget, got %d body=%s", rec.Code, rec.Body.String())
	}
}

func TestServerHealthRuntimeCheckAndMetricsAuth(t *testing.T) {
	state := &mockDockerState{
		rawLogs:  makeMuxLogFrame(2, "ok"),
		runtimes: []string{"runc"}, // runsc intentionally missing
	}
	dockerClient := newMockDockerClient(state)

	cfg := baseTestConfig("http://docker.mock")
	cfg.OCIRuntime = "runsc"
	cfg.RequireOCIRuntime = true
	exec := NewSandboxExecutor(cfg, dockerClient)
	handler := NewHTTPHandler(cfg, dockerClient, exec)

	// Health must return 503 when runsc is required but missing
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/health", nil))
	if rec.Code != http.StatusServiceUnavailable {
		t.Fatalf("expected 503 when runsc missing, got %d body=%s", rec.Code, rec.Body.String())
	}

	// Metrics requires X-Sandbox-Token
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/metrics", nil))
	if rec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 on /metrics without token, got %d", rec.Code)
	}

	req := httptest.NewRequest(http.MethodGet, "/metrics", nil)
	req.Header.Set("X-Sandbox-Token", "secret-token")
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), "sandbox_inflight_requests") {
		t.Fatalf("expected 200 with prometheus metrics, got %d body=%s", rec.Code, rec.Body.String())
	}
}
