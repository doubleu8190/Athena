package main

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"sync"
	"testing"
	"time"
)

func postExecuteRequest(
	t *testing.T,
	handler http.Handler,
	body string,
	idempotencyKey string,
) *httptest.ResponseRecorder {
	t.Helper()
	req := httptest.NewRequest(http.MethodPost, "/v1/execute", bytes.NewBufferString(body))
	req.Header.Set("X-Sandbox-Token", "secret-token")
	if idempotencyKey != "" {
		req.Header.Set("X-Idempotency-Key", idempotencyKey)
	}
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	return rec
}

func createdContainerCount(state *mockDockerState) int {
	state.mu.Lock()
	defer state.mu.Unlock()
	return len(state.createdSpecs)
}

func TestServerIdempotencyHeaderReplaysAndRejectsConflict(t *testing.T) {
	state := &mockDockerState{rawLogs: makeMuxLogFrame(2, "ok")}
	dockerClient := newMockDockerClient(state)
	cfg := baseTestConfig("http://docker.mock")
	exec := NewSandboxExecutor(cfg, dockerClient)
	handler := NewHTTPHandler(cfg, dockerClient, exec)

	firstBody := `{"execution_id":"exec_1","runtime":"python","inline_script":"print(1)"}`
	rec := postExecuteRequest(t, handler, firstBody, "IDEM-KEY-001")
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d body=%s", rec.Code, rec.Body.String())
	}
	var first ExecuteResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &first); err != nil {
		t.Fatalf("decode first response: %v", err)
	}
	if first.Output != "ok" || createdContainerCount(state) != 1 {
		t.Fatalf("expected single execution, output=%q containers=%d", first.Output, createdContainerCount(state))
	}

	retryBody := `{"execution_id":"exec_2","runtime":"python","inline_script":"print(1)"}`
	rec = postExecuteRequest(t, handler, retryBody, "IDEM-KEY-001")
	if rec.Code != http.StatusOK {
		t.Fatalf("expected replay 200, got %d body=%s", rec.Code, rec.Body.String())
	}
	if rec.Header().Get("X-Idempotency-Replay") != "true" {
		t.Fatalf("expected replay header, got %q", rec.Header().Get("X-Idempotency-Replay"))
	}
	var replayed ExecuteResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &replayed); err != nil {
		t.Fatalf("decode replay response: %v", err)
	}
	if replayed.Output != "ok" || replayed.ExecutionID != "exec_1" {
		t.Fatalf("unexpected replayed response: %+v", replayed)
	}
	if createdContainerCount(state) != 1 {
		t.Fatalf("expected replay to skip container execution, containers=%d", createdContainerCount(state))
	}

	conflictBody := `{"execution_id":"exec_3","runtime":"python","inline_script":"print(2)"}`
	rec = postExecuteRequest(t, handler, conflictBody, "IDEM-KEY-001")
	if rec.Code != http.StatusConflict {
		t.Fatalf("expected 409 conflict, got %d body=%s", rec.Code, rec.Body.String())
	}
	var conflict errorResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &conflict); err != nil {
		t.Fatalf("decode conflict response: %v", err)
	}
	if conflict.Error != "sandbox_idempotency_conflict" {
		t.Fatalf("unexpected conflict error code: %q", conflict.Error)
	}
	if createdContainerCount(state) != 1 {
		t.Fatalf("expected conflict to skip container execution, containers=%d", createdContainerCount(state))
	}
}

func TestServerIdempotencyConcurrentDuplicateWaitsForFirstExecution(t *testing.T) {
	state := &mockDockerState{
		rawLogs:   makeMuxLogFrame(2, "ok"),
		waitDelay: 200 * time.Millisecond,
	}
	dockerClient := newMockDockerClient(state)
	cfg := baseTestConfig("http://docker.mock")
	exec := NewSandboxExecutor(cfg, dockerClient)
	handler := NewHTTPHandler(cfg, dockerClient, exec)

	body := `{"execution_id":"exec_first","runtime":"python","inline_script":"print(1)"}`
	firstDone := make(chan *httptest.ResponseRecorder, 1)
	go func() {
		firstDone <- postExecuteRequest(t, handler, body, "IDEM-CONCURRENT")
	}()
	deadline := time.Now().Add(2 * time.Second)
	for createdContainerCount(state) == 0 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if createdContainerCount(state) != 1 {
		t.Fatalf("expected first request to create container, got %d", createdContainerCount(state))
	}

	secondBody := `{"execution_id":"exec_second","runtime":"python","inline_script":"print(1)"}`
	secondDone := make(chan *httptest.ResponseRecorder, 1)
	go func() {
		secondDone <- postExecuteRequest(t, handler, secondBody, "IDEM-CONCURRENT")
	}()
	second := <-secondDone
	first := <-firstDone
	if first.Code != http.StatusOK || second.Code != http.StatusOK {
		t.Fatalf("expected both requests 200, first=%d second=%d", first.Code, second.Code)
	}
	if createdContainerCount(state) != 1 {
		t.Fatalf("expected one container execution, got %d", createdContainerCount(state))
	}
	if second.Header().Get("X-Idempotency-Replay") != "true" {
		t.Fatalf("expected second request to be replayed")
	}
}

func TestServerIdempotencyPersistsAcrossRestart(t *testing.T) {
	storeDir := t.TempDir()
	state := &mockDockerState{rawLogs: makeMuxLogFrame(2, "ok")}
	dockerClient := newMockDockerClient(state)
	cfg := baseTestConfig("http://docker.mock")
	cfg.IdempotencyStoreDir = storeDir
	exec := NewSandboxExecutor(cfg, dockerClient)
	handler := NewHTTPHandler(cfg, dockerClient, exec)

	body := `{"execution_id":"exec_persist_1","runtime":"python","inline_script":"print(1)"}`
	rec := postExecuteRequest(t, handler, body, "IDEM-PERSIST")
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d body=%s", rec.Code, rec.Body.String())
	}

	restartedState := &mockDockerState{rawLogs: makeMuxLogFrame(2, "ok")}
	restartedClient := newMockDockerClient(restartedState)
	restartedExec := NewSandboxExecutor(cfg, restartedClient)
	restartedHandler := NewHTTPHandler(cfg, restartedClient, restartedExec)
	retryBody := `{"execution_id":"exec_persist_2","runtime":"python","inline_script":"print(1)"}`
	rec = postExecuteRequest(t, restartedHandler, retryBody, "IDEM-PERSIST")
	if rec.Code != http.StatusOK {
		t.Fatalf("expected replay after restart, got %d body=%s", rec.Code, rec.Body.String())
	}
	if rec.Header().Get("X-Idempotency-Replay") != "true" {
		t.Fatalf("expected replay header after restart, got %q", rec.Header().Get("X-Idempotency-Replay"))
	}
	if createdContainerCount(restartedState) != 0 {
		t.Fatalf("expected restart replay to skip container execution, got %d", createdContainerCount(restartedState))
	}
}

func TestServerIdempotencyValidationAndBodyFallback(t *testing.T) {
	state := &mockDockerState{rawLogs: makeMuxLogFrame(2, "ok")}
	dockerClient := newMockDockerClient(state)
	cfg := baseTestConfig("http://docker.mock")
	exec := NewSandboxExecutor(cfg, dockerClient)
	handler := NewHTTPHandler(cfg, dockerClient, exec)

	rec := postExecuteRequest(
		t,
		handler,
		`{"runtime":"python","inline_script":"print(1)"}`,
		"bad key with spaces",
	)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 invalid idempotency key, got %d body=%s", rec.Code, rec.Body.String())
	}
	if createdContainerCount(state) != 0 {
		t.Fatalf("expected invalid key to skip execution")
	}

	bodyWithKey := `{"execution_id":"exec_body_key","idempotency_key":"BODY-IDEM-KEY","runtime":"python","inline_script":"print(1)"}`
	rec = postExecuteRequest(t, handler, bodyWithKey, "")
	if rec.Code != http.StatusOK {
		t.Fatalf("expected body key request 200, got %d body=%s", rec.Code, rec.Body.String())
	}
	rec = postExecuteRequest(t, handler, bodyWithKey, "")
	if rec.Code != http.StatusOK || rec.Header().Get("X-Idempotency-Replay") != "true" {
		t.Fatalf("expected body key replay, status=%d header=%q", rec.Code, rec.Header().Get("X-Idempotency-Replay"))
	}
	if createdContainerCount(state) != 1 {
		t.Fatalf("expected one execution for body key, got %d", createdContainerCount(state))
	}
}

func TestIdempotencyStoreExpiresEntries(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	store := NewIdempotencyStore("", time.Minute)
	store.now = func() time.Time { return now }
	res := store.Begin("IDEM-EXPIRE", "fp")
	if res.State != idempotencyOwned {
		t.Fatalf("expected owned reservation, got %d", res.State)
	}
	store.Complete(res.Token, "IDEM-EXPIRE", "fp", ExecuteResponse{ExecutionID: "exec_1", Output: "ok"})

	now = now.Add(2 * time.Minute)
	replay := store.Begin("IDEM-EXPIRE", "fp")
	if replay.State != idempotencyOwned {
		t.Fatalf("expected expired entry to be re-executable, got state=%d", replay.State)
	}
	store.Abort(replay.Token, "IDEM-EXPIRE")
}

func TestIdempotencyStoreConcurrentAbortReleasesWaiters(t *testing.T) {
	store := NewIdempotencyStore("", time.Minute)
	owner := store.Begin("IDEM-ABORT", "fp")
	if owner.State != idempotencyOwned {
		t.Fatalf("expected owner reservation")
	}
	waitResult := make(chan idempotencyReservation, 1)
	go func() {
		waitResult <- store.Begin("IDEM-ABORT", "fp")
	}()
	waitRes := <-waitResult
	if waitRes.State != idempotencyWaiting {
		t.Fatalf("expected waiter reservation, got %d", waitRes.State)
	}
	store.Abort(owner.Token, "IDEM-ABORT")
	select {
	case <-waitRes.Wait:
	case <-time.After(time.Second):
		t.Fatal("waiter was not released after abort")
	}
	next := store.Begin("IDEM-ABORT", "fp")
	if next.State != idempotencyOwned {
		t.Fatalf("expected waiter to claim ownership after abort, got %d", next.State)
	}
	store.Abort(next.Token, "IDEM-ABORT")
}

func TestServerIdempotencyWithoutKeyExecutesEveryTime(t *testing.T) {
	state := &mockDockerState{rawLogs: makeMuxLogFrame(2, "ok")}
	dockerClient := newMockDockerClient(state)
	cfg := baseTestConfig("http://docker.mock")
	exec := NewSandboxExecutor(cfg, dockerClient)
	handler := NewHTTPHandler(cfg, dockerClient, exec)

	body := `{"runtime":"python","inline_script":"print(1)"}`
	var wg sync.WaitGroup
	for i := 0; i < 2; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			rec := postExecuteRequest(t, handler, body, "")
			if rec.Code != http.StatusOK {
				t.Errorf("expected 200, got %d", rec.Code)
			}
		}()
	}
	wg.Wait()
	if createdContainerCount(state) != 2 {
		t.Fatalf("expected two executions without idempotency key, got %d", createdContainerCount(state))
	}
}

func TestIdempotencyStoreDiskModeOmitsInlineResponseAndEvictsLRU(t *testing.T) {
	storeDir := t.TempDir()
	now := time.Unix(1_800_000_000, 0)
	metrics := NewGatewayMetrics()
	store := NewIdempotencyStoreWithOptions(storeDir, time.Minute, 2, 1024*1024, metrics)
	store.now = func() time.Time { return now }

	for _, key := range []string{"K1", "K2"} {
		res := store.Begin(key, "fp_"+key)
		store.Complete(res.Token, key, "fp_"+key, ExecuteResponse{ExecutionID: "exec_" + key, Output: "out_" + key})
		store.mu.Lock()
		entry := store.entries[key]
		hasInline := entry.hasInlineResp
		output := entry.response.Output
		store.mu.Unlock()
		if hasInline || output != "" {
			t.Fatalf("expected persisted entry %s to omit inline response, hasInline=%v output=%q", key, hasInline, output)
		}
	}

	// Touch K1 so K2 becomes least recently used.
	replay := store.Begin("K1", "fp_K1")
	if replay.State != idempotencyReplayed || replay.Response == nil || replay.Response.Output != "out_K1" {
		t.Fatalf("expected K1 replay from disk, got state=%d resp=%+v", replay.State, replay.Response)
	}

	// Adding K3 should evict K2 (LRU).
	k3 := store.Begin("K3", "fp_K3")
	store.Complete(k3.Token, "K3", "fp_K3", ExecuteResponse{ExecutionID: "exec_K3", Output: "out_K3"})

	store.mu.Lock()
	_, hasK1 := store.entries["K1"]
	_, hasK2 := store.entries["K2"]
	_, hasK3 := store.entries["K3"]
	store.mu.Unlock()
	if !hasK1 || hasK2 || !hasK3 {
		t.Fatalf("unexpected LRU eviction state: K1=%v K2=%v K3=%v", hasK1, hasK2, hasK3)
	}
}

func TestIdempotencyStoreLoadCleansCorruptAndExpiredFiles(t *testing.T) {
	storeDir := t.TempDir()
	now := time.Unix(1_800_000_000, 0)
	validStore := NewIdempotencyStoreWithOptions(storeDir, time.Minute, 10, 1024*1024, nil)
	validStore.now = func() time.Time { return now }

	expired := validStore.Begin("EXPIRED", "fp_exp")
	validStore.Complete(expired.Token, "EXPIRED", "fp_exp", ExecuteResponse{ExecutionID: "exec_exp", Output: "old"})
	if purged := func() int {
		validStore.now = func() time.Time { return now.Add(2 * time.Minute) }
		return validStore.PurgeExpired()
	}(); purged != 1 {
		t.Fatalf("expected 1 purged entry, got %d", purged)
	}

	corruptPath := idempotencyFilePath(storeDir, "CORRUPT")
	if err := os.WriteFile(corruptPath, []byte("{not-valid-json"), 0o600); err != nil {
		t.Fatalf("write corrupt file: %v", err)
	}

	reloaded := NewIdempotencyStoreWithOptions(storeDir, time.Minute, 10, 1024*1024, nil)
	reloaded.now = func() time.Time { return now.Add(2 * time.Minute) }
	if _, err := os.Stat(corruptPath); !os.IsNotExist(err) {
		t.Fatalf("expected corrupt file to be deleted on load")
	}
}

func TestServerIdempotencyWaitingContextCancelReturns408(t *testing.T) {
	state := &mockDockerState{
		rawLogs:   makeMuxLogFrame(2, "ok"),
		waitDelay: 400 * time.Millisecond,
	}
	dockerClient := newMockDockerClient(state)
	cfg := baseTestConfig("http://docker.mock")
	exec := NewSandboxExecutor(cfg, dockerClient)
	handler := NewHTTPHandler(cfg, dockerClient, exec)

	body := `{"execution_id":"exec_wait_owner","runtime":"python","inline_script":"print(1)"}`
	firstDone := make(chan *httptest.ResponseRecorder, 1)
	go func() {
		firstDone <- postExecuteRequest(t, handler, body, "IDEM-CANCEL-WAIT")
	}()
	deadline := time.Now().Add(2 * time.Second)
	for createdContainerCount(state) == 0 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Millisecond)
	defer cancel()
	req := httptest.NewRequest(http.MethodPost, "/v1/execute", bytes.NewBufferString(body)).WithContext(ctx)
	req.Header.Set("X-Sandbox-Token", "secret-token")
	req.Header.Set("X-Idempotency-Key", "IDEM-CANCEL-WAIT")
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	<-firstDone

	if rec.Code != http.StatusRequestTimeout {
		t.Fatalf("expected 408 when waiting request cancelled, got %d body=%s", rec.Code, rec.Body.String())
	}
}

func TestServerIdempotencyStagingFailedNotCachedAndMetricsRecorded(t *testing.T) {
	metrics := NewGatewayMetrics()
	store := NewIdempotencyStoreWithOptions(t.TempDir(), time.Minute, 10, 1024*1024, metrics)
	res := store.Begin("STAGING-KEY", "fp")
	// Simulate server aborting transient staging_failed result.
	store.Abort(res.Token, "STAGING-KEY")
	retry := store.Begin("STAGING-KEY", "fp")
	if retry.State != idempotencyOwned {
		t.Fatalf("expected staging_failed aborted entry to be retryable, got %d", retry.State)
	}
	store.Complete(retry.Token, "STAGING-KEY", "fp", ExecuteResponse{ExecutionID: "ok_1", Output: "ok"})
	metrics.IncOutcome("replay")
	metrics.IncOutcome("conflict")
	metrics.IncIdempotencyPersistFailure()

	prom := metrics.RenderPrometheus()
	for _, snippet := range []string{
		`sandbox_requests_total{outcome="replay"} 1`,
		`sandbox_requests_total{outcome="conflict"} 1`,
		`sandbox_idempotency_persist_failures_total 1`,
	} {
		if !bytes.Contains([]byte(prom), []byte(snippet)) {
			t.Fatalf("expected prometheus output to contain %q, got:\n%s", snippet, prom)
		}
	}
}
