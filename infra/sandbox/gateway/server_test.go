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

func TestServerCancelExecutionAuthAndValidation(t *testing.T) {
	state := &mockDockerState{rawLogs: makeMuxLogFrame(2, "ok")}
	dockerClient := newMockDockerClient(state)
	cfg := baseTestConfig("http://docker.mock")
	exec := NewSandboxExecutor(cfg, dockerClient)
	handler := NewHTTPHandler(cfg, dockerClient, exec)

	// 1. Unauthorized without token
	req := httptest.NewRequest(http.MethodPost, "/v1/executions/sbx_1/cancel", nil)
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 without token, got %d", rec.Code)
	}

	// 2. Invalid execution_id returns 400
	req = httptest.NewRequest(http.MethodPost, "/v1/executions/bad$id/cancel", nil)
	req.Header.Set("X-Sandbox-Token", "secret-token")
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for invalid execution_id, got %d body=%s", rec.Code, rec.Body.String())
	}

	// 3. Unknown execution_id returns 200 cancelled=false (idempotent)
	req = httptest.NewRequest(http.MethodPost, "/v1/executions/sbx_missing/cancel", nil)
	req.Header.Set("X-Sandbox-Token", "secret-token")
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 for missing execution, got %d body=%s", rec.Code, rec.Body.String())
	}
	var resp cancelResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil {
		t.Fatalf("decode cancel response: %v", err)
	}
	if resp.Cancelled || resp.ExecutionID != "sbx_missing" {
		t.Fatalf("unexpected cancel response: %+v", resp)
	}
}

func TestServerCancelRunningExecutionAndReplicaFallback(t *testing.T) {
	// 1. Cancel in-flight local execution
	state := &mockDockerState{
		rawLogs:   makeMuxLogFrame(2, "ok"),
		waitDelay: 5 * time.Second,
	}
	dockerClient := newMockDockerClient(state)
	cfg := baseTestConfig("http://docker.mock")
	exec := NewSandboxExecutor(cfg, dockerClient)
	handler := NewHTTPHandler(cfg, dockerClient, exec)

	execDone := make(chan *httptest.ResponseRecorder, 1)
	go func() {
		req := httptest.NewRequest(
			http.MethodPost,
			"/v1/execute",
			bytes.NewBufferString(`{"execution_id":"sbx_live_1","runtime":"python","inline_script":"print(1)","timeout_seconds":10}`),
		)
		req.Header.Set("X-Sandbox-Token", "secret-token")
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		execDone <- rec
	}()

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		state.mu.Lock()
		started := len(state.startedIDs) > 0
		state.mu.Unlock()
		if started {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}

	cancelReq := httptest.NewRequest(http.MethodPost, "/v1/executions/sbx_live_1/cancel", nil)
	cancelReq.Header.Set("X-Sandbox-Token", "secret-token")
	cancelRec := httptest.NewRecorder()
	handler.ServeHTTP(cancelRec, cancelReq)
	if cancelRec.Code != http.StatusOK {
		t.Fatalf("expected 200 on cancel, got %d body=%s", cancelRec.Code, cancelRec.Body.String())
	}
	var cResp cancelResponse
	if err := json.Unmarshal(cancelRec.Body.Bytes(), &cResp); err != nil {
		t.Fatalf("decode cancel response: %v", err)
	}
	if !cResp.Cancelled {
		t.Fatalf("expected cancelled=true for running execution")
	}

	select {
	case execRec := <-execDone:
		if execRec.Code != http.StatusRequestTimeout {
			t.Fatalf("expected 408 sandbox_cancelled on execute, got %d body=%s", execRec.Code, execRec.Body.String())
		}
		if !strings.Contains(execRec.Body.String(), "sandbox_cancelled") {
			t.Fatalf("expected sandbox_cancelled error code, got %s", execRec.Body.String())
		}
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for cancelled execute request to finish")
	}

	state.mu.Lock()
	killed := append([]string(nil), state.killedIDs...)
	state.mu.Unlock()
	if len(killed) == 0 {
		t.Fatalf("expected KillContainer to be called for cancelled execution")
	}

	// 2. Fallback to Docker label lookup when not tracked in activeExecs
	replicaState := &mockDockerState{
		listedContainers: []ContainerSummary{
			{
				ID:     "ctr_replica_1",
				State:  "running",
				Labels: map[string]string{"athena.execution_id": "sbx_other_replica"},
			},
			{
				ID:     "ctr_replica_dead",
				State:  "exited",
				Labels: map[string]string{"athena.execution_id": "sbx_other_replica"},
			},
		},
	}
	replicaDocker := newMockDockerClient(replicaState)
	replicaExec := NewSandboxExecutor(cfg, replicaDocker)
	replicaHandler := NewHTTPHandler(cfg, replicaDocker, replicaExec)

	req := httptest.NewRequest(http.MethodPost, "/v1/executions/sbx_other_replica/cancel", nil)
	req.Header.Set("X-Sandbox-Token", "secret-token")
	rec := httptest.NewRecorder()
	replicaHandler.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 on replica cancel, got %d body=%s", rec.Code, rec.Body.String())
	}
	var rResp cancelResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &rResp); err != nil {
		t.Fatalf("decode replica cancel response: %v", err)
	}
	if !rResp.Cancelled {
		t.Fatalf("expected cancelled=true for replica fallback container")
	}
	replicaState.mu.Lock()
	replicaKilled := append([]string(nil), replicaState.killedIDs...)
	replicaState.mu.Unlock()
	if len(replicaKilled) != 1 || replicaKilled[0] != "ctr_replica_1" {
		t.Fatalf("expected only ctr_replica_1 killed, got %v", replicaKilled)
	}
}
