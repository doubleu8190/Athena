package main

import (
	"archive/tar"
	"archive/zip"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

type mockDockerState struct {
	mu                      sync.Mutex
	pingErr                 bool
	runtimes                []string
	createdSpecs            []ContainerCreateRequest
	putArchives             [][]byte
	putArchivePaths         []string
	startedIDs              []string
	killedIDs               []string
	removedIDs              []string
	removeFailuresRemaining int
	attachDelay             time.Duration
	waitDelay               time.Duration
	waitStatusCode          int64
	oomKilled               bool
	rawLogs                 []byte
	outputsTar              []byte
	outputsNotFound         bool
	listedContainers        []ContainerSummary
}

type handlerRoundTripper struct {
	handler http.Handler
}

func (rt handlerRoundTripper) RoundTrip(req *http.Request) (*http.Response, error) {
	rec := httptest.NewRecorder()
	rt.handler.ServeHTTP(rec, req)
	if err := req.Context().Err(); err != nil {
		return nil, err
	}
	return rec.Result(), nil
}

func newMockDockerClient(state *mockDockerState) *HTTPDDockerClient {
	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.Method == http.MethodGet && r.URL.Path == "/_ping":
			state.mu.Lock()
			pingErr := state.pingErr
			state.mu.Unlock()
			if pingErr {
				w.WriteHeader(http.StatusServiceUnavailable)
				return
			}
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte("OK"))

		case r.Method == http.MethodGet && r.URL.Path == "/info":
			state.mu.Lock()
			runtimes := state.runtimes
			if runtimes == nil {
				runtimes = []string{"runc", "runsc"}
			}
			state.mu.Unlock()
			rtMap := make(map[string]any, len(runtimes))
			for _, rt := range runtimes {
				rtMap[rt] = map[string]any{"path": rt}
			}
			w.Header().Set("Content-Type", "application/json")
			_ = json.NewEncoder(w).Encode(map[string]any{
				"Runtimes":       rtMap,
				"DefaultRuntime": "runc",
			})

		case r.Method == http.MethodPost && r.URL.Path == "/containers/create":
			var spec ContainerCreateRequest
			if err := json.NewDecoder(r.Body).Decode(&spec); err != nil {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			state.mu.Lock()
			state.createdSpecs = append(state.createdSpecs, spec)
			state.mu.Unlock()
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusCreated)
			_ = json.NewEncoder(w).Encode(map[string]string{"Id": "ctr_test_1"})

		case r.Method == http.MethodPut && strings.HasSuffix(r.URL.Path, "/archive"):
			data, _ := io.ReadAll(r.Body)
			state.mu.Lock()
			state.putArchives = append(state.putArchives, data)
			state.putArchivePaths = append(state.putArchivePaths, r.URL.Query().Get("path"))
			state.mu.Unlock()
			w.WriteHeader(http.StatusOK)

		case r.Method == http.MethodPost && strings.HasSuffix(r.URL.Path, "/attach"):
			state.mu.Lock()
			attachDelay := state.attachDelay
			logs := append([]byte(nil), state.rawLogs...)
			tarData := append([]byte(nil), state.outputsTar...)
			notFound := state.outputsNotFound
			state.mu.Unlock()
			if attachDelay > 0 {
				select {
				case <-time.After(attachDelay):
				case <-r.Context().Done():
					return
				}
			}
			w.Header().Set("Content-Type", "application/vnd.docker.raw-stream")
			w.WriteHeader(http.StatusOK)
			if len(logs) > 0 {
				_, _ = w.Write(logs)
			}
			if !notFound && len(tarData) > 0 {
				_, _ = w.Write(makeMuxBytesFrame(1, tarData))
			}

		case r.Method == http.MethodPost && strings.HasSuffix(r.URL.Path, "/start"):
			parts := strings.Split(r.URL.Path, "/")
			state.mu.Lock()
			state.startedIDs = append(state.startedIDs, parts[2])
			state.mu.Unlock()
			w.WriteHeader(http.StatusNoContent)

		case r.Method == http.MethodPost && strings.HasSuffix(r.URL.Path, "/wait"):
			state.mu.Lock()
			delay := state.waitDelay
			code := state.waitStatusCode
			state.mu.Unlock()
			if delay > 0 {
				select {
				case <-time.After(delay):
				case <-r.Context().Done():
					return
				}
			}
			w.Header().Set("Content-Type", "application/json")
			_ = json.NewEncoder(w).Encode(map[string]int64{"StatusCode": code})

		case r.Method == http.MethodPost && strings.HasSuffix(r.URL.Path, "/kill"):
			parts := strings.Split(r.URL.Path, "/")
			state.mu.Lock()
			state.killedIDs = append(state.killedIDs, parts[2])
			state.mu.Unlock()
			w.WriteHeader(http.StatusNoContent)

		case r.Method == http.MethodGet && strings.HasSuffix(r.URL.Path, "/logs"):
			state.mu.Lock()
			logs := state.rawLogs
			state.mu.Unlock()
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write(logs)

		case r.Method == http.MethodGet && strings.HasSuffix(r.URL.Path, "/archive"):
			state.mu.Lock()
			notFound := state.outputsNotFound
			tarData := state.outputsTar
			state.mu.Unlock()
			if notFound || len(tarData) == 0 {
				w.WriteHeader(http.StatusNotFound)
				return
			}
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write(tarData)

		case r.Method == http.MethodDelete && strings.HasPrefix(r.URL.Path, "/containers/"):
			parts := strings.Split(r.URL.Path, "/")
			state.mu.Lock()
			if state.removeFailuresRemaining > 0 {
				state.removeFailuresRemaining--
				state.mu.Unlock()
				w.WriteHeader(http.StatusInternalServerError)
				return
			}
			state.removedIDs = append(state.removedIDs, parts[2])
			state.mu.Unlock()
			w.WriteHeader(http.StatusNoContent)

		case r.Method == http.MethodGet && r.URL.Path == "/containers/json":
			state.mu.Lock()
			list := state.listedContainers
			state.mu.Unlock()
			w.Header().Set("Content-Type", "application/json")
			_ = json.NewEncoder(w).Encode(list)

		case r.Method == http.MethodGet && r.URL.Path != "/containers/json" && strings.HasPrefix(r.URL.Path, "/containers/") && strings.HasSuffix(r.URL.Path, "/json"):
			parts := strings.Split(r.URL.Path, "/")
			state.mu.Lock()
			oomKilled := state.oomKilled
			exitCode := state.waitStatusCode
			state.mu.Unlock()
			w.Header().Set("Content-Type", "application/json")
			_ = json.NewEncoder(w).Encode(map[string]any{
				"Id": parts[2],
				"State": map[string]any{
					"Status":    "exited",
					"Running":   false,
					"OOMKilled": oomKilled,
					"ExitCode":  exitCode,
				},
			})

		default:
			w.WriteHeader(http.StatusNotFound)
		}
	})
	return &HTTPDDockerClient{
		baseURL: "http://docker.mock",
		httpClient: &http.Client{
			Transport: handlerRoundTripper{handler: handler},
		},
	}
}

func baseTestConfig(dockerHost string) Config {
	return Config{
		ListenAddr:            ":8090",
		DockerHost:            dockerHost,
		AuthToken:             "secret-token",
		RuntimeImage:          "athena-sandbox-runtime:latest",
		MemoryMB:              768,
		WorkspaceMB:           256,
		CPUs:                  1.0,
		PidsLimit:             64,
		TmpfsMB:               128,
		FSizeMB:               50,
		NoFile:                256,
		DefaultTimeout:        10 * time.Second,
		MaxTimeout:            30 * time.Second,
		MaxConcurrency:        2,
		MaxRequestBytes:       8 * 1024 * 1024,
		MaxOutputBytes:        64 * 1024,
		MaxArtifactFiles:      5,
		MaxArtifactFileBytes:  1024 * 1024,
		MaxArtifactsTotalByte: 2 * 1024 * 1024,
		GCInterval:            60 * time.Second,
	}
}

func makeMuxLogFrame(streamType byte, text string) []byte {
	return makeMuxBytesFrame(streamType, []byte(text))
}

func makeMuxBytesFrame(streamType byte, payload []byte) []byte {
	var buf bytes.Buffer
	var hdr [8]byte
	hdr[0] = streamType
	binary.BigEndian.PutUint32(hdr[4:8], uint32(len(payload)))
	buf.Write(hdr[:])
	buf.Write(payload)
	return buf.Bytes()
}

func makeZipBase64(files map[string]string) string {
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	for name, content := range files {
		w, _ := zw.Create(name)
		_, _ = w.Write([]byte(content))
	}
	_ = zw.Close()
	return base64.StdEncoding.EncodeToString(buf.Bytes())
}

func TestExecuteHardcodesSecurityFlagsAndDemuxesLogsAndArtifacts(t *testing.T) {
	var tarBuf bytes.Buffer
	tw := tar.NewWriter(&tarBuf)
	_ = tw.WriteHeader(&tar.Header{Typeflag: tar.TypeDir, Name: "outputs/", Mode: 0755})
	// Symlink inside outputs must be filtered out
	_ = tw.WriteHeader(&tar.Header{Typeflag: tar.TypeSymlink, Name: "outputs/evil_link", Linkname: "/etc/passwd", Mode: 0777})
	// Regular nested output file
	csvBody := []byte("col1,col2\n1,2\n")
	_ = tw.WriteHeader(&tar.Header{Typeflag: tar.TypeReg, Name: "outputs/charts/summary.csv", Size: int64(len(csvBody)), Mode: 0644})
	_, _ = tw.Write(csvBody)
	_ = tw.Close()

	var logs bytes.Buffer
	logs.Write(makeMuxLogFrame(2, "hello stdout\n"))
	logs.Write(makeMuxLogFrame(2, "warn stderr\n"))

	state := &mockDockerState{
		rawLogs:    logs.Bytes(),
		outputsTar: tarBuf.Bytes(),
	}
	dockerClient := newMockDockerClient(state)

	cfg := baseTestConfig("http://docker.mock")
	cfg.OCIRuntime = "runsc"
	exec := NewSandboxExecutor(cfg, dockerClient)

	resp, err := exec.Execute(context.Background(), &ExecuteRequest{
		ExecutionID:      "exec_1",
		Runtime:          "python",
		InlineScript:     "print('hi')",
		ParametersJSON:   `{"month":"2026-12"}`,
		TimeoutSeconds:   15,
		InputFiles:       []InputFile{{Filename: "../dir/data.csv", ContentBase64: base64.StdEncoding.EncodeToString([]byte("a,b\n"))}},
	})
	if err != nil {
		t.Fatalf("Execute failed: %v", err)
	}
	if resp.ExitCode != 0 || resp.TimedOut {
		t.Fatalf("unexpected status: exit=%d timedOut=%v", resp.ExitCode, resp.TimedOut)
	}
	if resp.Output != "hello stdout\nwarn stderr\n" {
		t.Fatalf("unexpected output: %q", resp.Output)
	}
	if len(resp.Artifacts) != 1 || resp.Artifacts[0].Filename != "charts_summary.csv" {
		t.Fatalf("unexpected artifacts: %+v", resp.Artifacts)
	}
	if len(resp.Warnings) != 1 || resp.Warnings[0] != "skipped_non_regular_artifact" {
		t.Fatalf("expected symlink skip warning, got: %v", resp.Warnings)
	}

	state.mu.Lock()
	defer state.mu.Unlock()
	if len(state.createdSpecs) != 1 {
		t.Fatalf("expected 1 created container, got %d", len(state.createdSpecs))
	}
	spec := state.createdSpecs[0]
	if spec.HostConfig.NetworkMode != "none" || !spec.NetworkDisabled {
		t.Fatalf("expected network disabled, got mode=%s disabled=%v", spec.HostConfig.NetworkMode, spec.NetworkDisabled)
	}
	if !spec.HostConfig.ReadonlyRootfs || spec.HostConfig.Privileged {
		t.Fatalf("expected readonly rootfs & non-privileged")
	}
	if len(spec.HostConfig.CapDrop) != 1 || spec.HostConfig.CapDrop[0] != "ALL" {
		t.Fatalf("expected CapDrop ALL, got %v", spec.HostConfig.CapDrop)
	}
	if spec.User != "1000:1000" {
		t.Fatalf("expected user 1000:1000, got %s", spec.User)
	}
	if spec.HostConfig.MemorySwap != spec.HostConfig.Memory {
		t.Fatalf("expected MemorySwap == Memory")
	}
	if len(spec.HostConfig.Binds) != 0 {
		t.Fatalf("expected no binds, got %v", spec.HostConfig.Binds)
	}
	if spec.HostConfig.Runtime != "runsc" {
		t.Fatalf("expected runtime runsc, got %q", spec.HostConfig.Runtime)
	}
	if len(state.removedIDs) != 1 {
		t.Fatalf("expected container removed in defer")
	}
	if spec.HostConfig.Tmpfs["/workspace"] != "rw,exec,nosuid,nodev,size=256m,uid=1000,gid=1000,mode=0755" {
		t.Fatalf("expected /workspace tmpfs quota, got %q", spec.HostConfig.Tmpfs["/workspace"])
	}
	if _, ok := spec.Volumes["/sandbox-in"]; !ok || len(spec.Volumes) != 1 {
		t.Fatalf("expected only /sandbox-in staging volume, got %+v", spec.Volumes)
	}
	if len(state.putArchivePaths) != 1 || state.putArchivePaths[0] != "/sandbox-in" {
		t.Fatalf("expected PutArchive to /sandbox-in, got %v", state.putArchivePaths)
	}

	// Verify uploaded workspace tar contains inline script, sanitized input, and params.json
	tr := tar.NewReader(bytes.NewReader(state.putArchives[0]))
	seenEntries := map[string]bool{}
	for {
		hdr, terr := tr.Next()
		if terr == io.EOF {
			break
		}
		if terr != nil {
			t.Fatalf("tar read error: %v", terr)
		}
		seenEntries[hdr.Name] = true
	}
	for _, want := range []string{"_inline/script.py", "inputs/data.csv", "params.json"} {
		if !seenEntries[want] {
			t.Fatalf("expected %s in workspace tar, got %v", want, seenEntries)
		}
	}
}

func TestExecuteTimeoutKillsAndRemovesContainer(t *testing.T) {
	state := &mockDockerState{
		waitDelay: 5 * time.Second,
		rawLogs:   makeMuxLogFrame(2, "partial"),
	}
	dockerClient := newMockDockerClient(state)

	cfg := baseTestConfig("http://docker.mock")
	cfg.DefaultTimeout = 100 * time.Millisecond
	exec := NewSandboxExecutor(cfg, dockerClient)

	resp, err := exec.Execute(context.Background(), &ExecuteRequest{
		Runtime:      "bash",
		InlineScript: "sleep 30",
	})
	if err != nil {
		t.Fatalf("Execute failed: %v", err)
	}
	if !resp.TimedOut || resp.ExitCode != -1 {
		t.Fatalf("expected timeout result, got timedOut=%v exit=%d", resp.TimedOut, resp.ExitCode)
	}
	state.mu.Lock()
	defer state.mu.Unlock()
	if len(state.killedIDs) != 1 || len(state.removedIDs) != 1 {
		t.Fatalf("expected kill and remove called, killed=%v removed=%v", state.killedIDs, state.removedIDs)
	}
}

func TestExecuteRejectsZipSlipAndRespectsLimits(t *testing.T) {
	state := &mockDockerState{}
	dockerClient := newMockDockerClient(state)

	cfg := baseTestConfig("http://docker.mock")
	cfg.MaxOutputBytes = 5
	cfg.MaxArtifactFiles = 1
	cfg.MaxArtifactFileBytes = 10
	exec := NewSandboxExecutor(cfg, dockerClient)

	_, err := exec.Execute(context.Background(), &ExecuteRequest{
		Runtime:          "python",
		Entrypoint:       "scripts/run.py",
		PackageZipBase64: makeZipBase64(map[string]string{"../../etc/passwd": "oops"}),
	})
	if !errors.Is(err, ErrInvalidRequest) {
		t.Fatalf("expected ErrInvalidRequest for zip slip, got %v", err)
	}

	// Test output truncation and artifact caps
	var tarBuf bytes.Buffer
	tw := tar.NewWriter(&tarBuf)
	tooBig := bytes.Repeat([]byte("X"), 20)
	_ = tw.WriteHeader(&tar.Header{Typeflag: tar.TypeReg, Name: "outputs/big.bin", Size: int64(len(tooBig)), Mode: 0644})
	_, _ = tw.Write(tooBig)
	okFile := []byte("ok")
	_ = tw.WriteHeader(&tar.Header{Typeflag: tar.TypeReg, Name: "outputs/a.txt", Size: int64(len(okFile)), Mode: 0644})
	_, _ = tw.Write(okFile)
	_ = tw.WriteHeader(&tar.Header{Typeflag: tar.TypeReg, Name: "outputs/b.txt", Size: int64(len(okFile)), Mode: 0644})
	_, _ = tw.Write(okFile)
	_ = tw.Close()

	state.rawLogs = makeMuxLogFrame(2, "0123456789")
	state.outputsTar = tarBuf.Bytes()

	resp, err := exec.Execute(context.Background(), &ExecuteRequest{
		Runtime:          "sh",
		Entrypoint:       "scripts/run.sh",
		PackageZipBase64: makeZipBase64(map[string]string{"scripts/run.sh": "echo hi"}),
	})
	if err != nil {
		t.Fatalf("Execute failed: %v", err)
	}
	if resp.Output != "01234" || !resp.Truncated {
		t.Fatalf("expected truncated 5-byte output, got %q truncated=%v", resp.Output, resp.Truncated)
	}
	if len(resp.Artifacts) != 1 || resp.Artifacts[0].Filename != "a.txt" || !resp.ArtifactsTruncated {
		t.Fatalf("expected 1 capped artifact and truncated=true, got %+v truncated=%v", resp.Artifacts, resp.ArtifactsTruncated)
	}
}

func TestSweepOrphansRemovesStaleContainers(t *testing.T) {
	now := time.Now().Unix()
	state := &mockDockerState{
		listedContainers: []ContainerSummary{
			{ID: "stale_1", Created: now - 1000, Labels: map[string]string{"athena.sandbox": "true", "athena.created_at": "1000"}},
			{ID: "fresh_1", Created: now - 5, Labels: map[string]string{"athena.sandbox": "true"}},
		},
	}
	dockerClient := newMockDockerClient(state)

	cfg := baseTestConfig("http://docker.mock")
	exec := NewSandboxExecutor(cfg, dockerClient)

	removed := exec.SweepOrphans(context.Background())
	if removed != 1 {
		t.Fatalf("expected 1 orphan removed, got %d", removed)
	}
	state.mu.Lock()
	defer state.mu.Unlock()
	if len(state.removedIDs) != 1 || state.removedIDs[0] != "stale_1" {
		t.Fatalf("expected stale_1 removed, got %v", state.removedIDs)
	}
}

type ctxBlockingBody struct {
	ctx context.Context
}

func (b *ctxBlockingBody) Read(_ []byte) (int, error) {
	<-b.ctx.Done()
	return 0, b.ctx.Err()
}

func (b *ctxBlockingBody) Close() error { return nil }

type roundTripFunc func(*http.Request) (*http.Response, error)

func (f roundTripFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestExecuteTimeoutAfterWaitHeadersFlushedReturnsTimedOutNot503(t *testing.T) {
	var killed bool
	var mu sync.Mutex
	client := &HTTPDDockerClient{
		baseURL: "http://docker.mock",
		httpClient: &http.Client{
			Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
				switch {
				case req.Method == http.MethodPost && req.URL.Path == "/containers/create":
					rec := httptest.NewRecorder()
					rec.Header().Set("Content-Type", "application/json")
					rec.WriteHeader(http.StatusCreated)
					_, _ = rec.WriteString(`{"Id":"ctr_hang_1"}`)
					return rec.Result(), nil
				case req.Method == http.MethodPut && strings.HasSuffix(req.URL.Path, "/archive"):
					rec := httptest.NewRecorder()
					rec.WriteHeader(http.StatusOK)
					return rec.Result(), nil
				case req.Method == http.MethodPost && strings.HasSuffix(req.URL.Path, "/attach"):
					rec := httptest.NewRecorder()
					rec.Header().Set("Content-Type", "application/vnd.docker.raw-stream")
					rec.WriteHeader(http.StatusOK)
					_, _ = rec.Write(makeMuxLogFrame(2, "before_hang\n"))
					return rec.Result(), nil
				case req.Method == http.MethodPost && strings.HasSuffix(req.URL.Path, "/start"):
					rec := httptest.NewRecorder()
					rec.WriteHeader(http.StatusNoContent)
					return rec.Result(), nil
				case req.Method == http.MethodPost && strings.HasSuffix(req.URL.Path, "/wait"):
					// Real Docker flushes 200 OK headers immediately, then blocks body until container exits or ctx expires.
					return &http.Response{
						StatusCode: http.StatusOK,
						Header:     http.Header{"Content-Type": []string{"application/json"}},
						Body:       &ctxBlockingBody{ctx: req.Context()},
					}, nil
				case req.Method == http.MethodPost && strings.HasSuffix(req.URL.Path, "/kill"):
					mu.Lock()
					killed = true
					mu.Unlock()
					rec := httptest.NewRecorder()
					rec.WriteHeader(http.StatusNoContent)
					return rec.Result(), nil
				case req.Method == http.MethodDelete && strings.HasPrefix(req.URL.Path, "/containers/"):
					rec := httptest.NewRecorder()
					rec.WriteHeader(http.StatusNoContent)
					return rec.Result(), nil
				default:
					rec := httptest.NewRecorder()
					rec.WriteHeader(http.StatusNotFound)
					return rec.Result(), nil
				}
			}),
		},
	}

	cfg := baseTestConfig("http://docker.mock")
	cfg.DefaultTimeout = 80 * time.Millisecond
	exec := NewSandboxExecutor(cfg, client)

	resp, err := exec.Execute(context.Background(), &ExecuteRequest{
		Runtime:      "bash",
		InlineScript: "echo before_hang; sleep 30",
	})
	if err != nil {
		t.Fatalf("expected timeout response without ErrDockerUnavailable, got err=%v", err)
	}
	if !resp.TimedOut || resp.ExitCode != -1 {
		t.Fatalf("expected timed_out=true exit=-1, got timed_out=%v exit=%d", resp.TimedOut, resp.ExitCode)
	}
	if !strings.Contains(resp.Output, "before_hang") {
		t.Fatalf("expected partial output preserved, got %q", resp.Output)
	}
	mu.Lock()
	defer mu.Unlock()
	if !killed {
		t.Fatalf("expected container killed on wait body timeout")
	}
}

func TestExecuteAllowsJavaUploadSizedSkillZipAndMetadata(t *testing.T) {
	var zipBuf bytes.Buffer
	zw := zip.NewWriter(&zipBuf)
	// Add directory entries + 500 non-directory files + macOS metadata + 22 MiB file + 60 MiB total
	for i := 0; i < 20; i++ {
		_, _ = zw.Create(strings.Repeat("d/", 1) + "dir_" + string(rune('a'+i)) + "/")
	}
	wMeta, _ := zw.Create("__MACOSX/.DS_Store")
	_, _ = wMeta.Write([]byte("meta"))
	wScript, _ := zw.Create("scripts/run.py")
	_, _ = wScript.Write([]byte("print('ok')"))

	bigChunk := bytes.Repeat([]byte("A"), 22*1024*1024)
	for _, name := range []string{"data/part1.bin", "data/part2.bin", "data/part3.bin"} {
		w, _ := zw.CreateHeader(&zip.FileHeader{
			Name:   name,
			Method: zip.Store,
		})
		_, _ = w.Write(bigChunk)
	}
	_ = zw.Close()

	norm := normalizedRequest{
		executionID:    "exec_big_zip",
		runtime:        "python",
		entrypoint:     "scripts/run.py",
		packageZip:     zipBuf.Bytes(),
		parametersJSON: "{}",
	}
	tarBytes, ep, err := buildWorkspaceTar(norm)
	if err != nil {
		t.Fatalf("expected Java-valid 66 MiB / 22 MiB-file skill zip to succeed, got err=%v", err)
	}
	if ep != "scripts/run.py" || len(tarBytes) == 0 {
		t.Fatalf("unexpected tar output: ep=%q len=%d", ep, len(tarBytes))
	}
}

func TestExecuteInputFilenameDeduplicationAvoidsSilentOverwrite(t *testing.T) {
	state := &mockDockerState{
		rawLogs: makeMuxLogFrame(2, "ok\n"),
	}
	exec := NewSandboxExecutor(baseTestConfig("http://docker.mock"), newMockDockerClient(state))

	_, err := exec.Execute(context.Background(), &ExecuteRequest{
		Runtime:      "python",
		InlineScript: "print('ok')",
		InputFiles: []InputFile{
			{Filename: "report.csv", ContentBase64: base64.StdEncoding.EncodeToString([]byte("first"))},
			{Filename: "report.csv", ContentBase64: base64.StdEncoding.EncodeToString([]byte("second"))},
			{Filename: "report_2.csv", ContentBase64: base64.StdEncoding.EncodeToString([]byte("third"))},
		},
	})
	if err != nil {
		t.Fatalf("Execute failed: %v", err)
	}

	got := map[string]string{}
	tr := tar.NewReader(bytes.NewReader(state.putArchives[0]))
	for {
		hdr, terr := tr.Next()
		if terr == io.EOF {
			break
		}
		if terr != nil {
			t.Fatalf("tar read error: %v", terr)
		}
		if strings.HasPrefix(hdr.Name, "inputs/") && hdr.Typeflag == tar.TypeReg {
			b, _ := io.ReadAll(tr)
			got[hdr.Name] = string(b)
		}
	}
	if got["inputs/report.csv"] != "first" || got["inputs/report_2.csv"] != "second" || got["inputs/report_2_2.csv"] != "third" {
		t.Fatalf("expected 3 collision-free input files, got %+v", got)
	}
}

func TestBuildWorkspaceTarSkipsReservedOutputsAndInputsFromZip(t *testing.T) {
	var zipBuf bytes.Buffer
	zw := zip.NewWriter(&zipBuf)
	entries := map[string]string{
		"__MACOSX/.DS_Store": "meta",
		"outputs/x.txt":      "spoofed output",
		"inputs/y.txt":       "spoofed input",
		"_inline/script.py":  "spoofed inline",
		"params.json":        "{\"spoof\":true}",
		"scripts/run.py":     "print('ok')",
	}
	for name, content := range entries {
		w, _ := zw.Create(name)
		_, _ = w.Write([]byte(content))
	}
	_ = zw.Close()

	norm := normalizedRequest{
		executionID:    "exec_skip_reserved",
		runtime:        "python",
		entrypoint:     "scripts/run.py",
		packageZip:     zipBuf.Bytes(),
		parametersJSON: "{}",
	}
	tarBytes, _, err := buildWorkspaceTar(norm)
	if err != nil {
		t.Fatalf("buildWorkspaceTar failed: %v", err)
	}

	seenFiles := map[string]bool{}
	tr := tar.NewReader(bytes.NewReader(tarBytes))
	for {
		hdr, terr := tr.Next()
		if terr == io.EOF {
			break
		}
		if terr != nil {
			t.Fatalf("tar read error: %v", terr)
		}
		if hdr.Typeflag == tar.TypeReg {
			seenFiles[hdr.Name] = true
		}
	}
	for _, forbidden := range []string{"outputs/x.txt", "inputs/y.txt", "_inline/script.py", "__MACOSX/.DS_Store"} {
		if seenFiles[forbidden] {
			t.Fatalf("expected %s to be skipped from zip, got files=%+v", forbidden, seenFiles)
		}
	}
	if !seenFiles["scripts/run.py"] || !seenFiles["params.json"] {
		t.Fatalf("expected scripts/run.py and generated params.json, got %+v", seenFiles)
	}
}

func TestExecuteConfiguresLogRotationAndNprocUlimit(t *testing.T) {
	state := &mockDockerState{
		rawLogs: makeMuxLogFrame(2, "ok\n"),
	}
	cfg := baseTestConfig("http://docker.mock")
	cfg.LogDriver = "json-file"
	cfg.LogMaxSize = "10m"
	cfg.LogMaxFile = "2"
	cfg.PidsLimit = 64
	exec := NewSandboxExecutor(cfg, newMockDockerClient(state))

	_, err := exec.Execute(context.Background(), &ExecuteRequest{
		Runtime:      "python",
		InlineScript: "print(1)",
	})
	if err != nil {
		t.Fatalf("Execute failed: %v", err)
	}
	if len(state.createdSpecs) != 1 {
		t.Fatalf("expected 1 created spec, got %d", len(state.createdSpecs))
	}
	hc := state.createdSpecs[0].HostConfig
	if hc.LogConfig == nil || hc.LogConfig.Type != "json-file" || hc.LogConfig.Config["max-size"] != "10m" || hc.LogConfig.Config["max-file"] != "2" {
		t.Fatalf("unexpected LogConfig: %+v", hc.LogConfig)
	}
	hasNproc := false
	for _, u := range hc.Ulimits {
		if u.Name == "nproc" && u.Soft == 64 && u.Hard == 64 {
			hasNproc = true
		}
	}
	if !hasNproc {
		t.Fatalf("expected nproc ulimit=64, got %+v", hc.Ulimits)
	}
}

func TestExecuteKillsContainerOnLogStreamBudgetExceeded(t *testing.T) {
	var logs bytes.Buffer
	logs.Write(makeMuxLogFrame(2, strings.Repeat("A", 3000)))
	logs.Write(makeMuxLogFrame(2, strings.Repeat("B", 3000)))

	state := &mockDockerState{
		rawLogs: logs.Bytes(),
	}
	cfg := baseTestConfig("http://docker.mock")
	cfg.MaxOutputBytes = 1024
	cfg.MaxLogStreamBytes = 4096
	exec := NewSandboxExecutor(cfg, newMockDockerClient(state))

	resp, err := exec.Execute(context.Background(), &ExecuteRequest{
		Runtime:      "python",
		InlineScript: "print('spam')",
	})
	if err != nil {
		t.Fatalf("Execute failed: %v", err)
	}
	if !resp.Truncated || resp.TerminationReason != "log_limit_exceeded" {
		t.Fatalf("expected truncated & log_limit_exceeded, got %+v", resp)
	}
	// Give async kill goroutine a moment to record
	deadline := time.Now().Add(500 * time.Millisecond)
	for time.Now().Before(deadline) {
		state.mu.Lock()
		killed := len(state.killedIDs)
		state.mu.Unlock()
		if killed > 0 {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("expected KillContainer to be called on log stream overflow")
}

func TestExecuteAttachHandshakeTimeoutReleasesSlotAndRemovesContainer(t *testing.T) {
	state := &mockDockerState{
		attachDelay: 2 * time.Second,
	}
	cfg := baseTestConfig("http://docker.mock")
	cfg.MaxConcurrency = 1
	cfg.AttachTimeout = 80 * time.Millisecond
	exec := NewSandboxExecutor(cfg, newMockDockerClient(state))

	_, err := exec.Execute(context.Background(), &ExecuteRequest{
		Runtime:      "python",
		InlineScript: "print(1)",
	})
	if err == nil {
		t.Fatalf("expected attach timeout error")
	}
	if len(exec.sem) != 0 {
		t.Fatalf("expected semaphore slot to be released, len=%d", len(exec.sem))
	}
	state.mu.Lock()
	removed := len(state.removedIDs)
	state.mu.Unlock()
	if removed != 1 {
		t.Fatalf("expected container to be removed on attach timeout, removed=%d", removed)
	}
}

func TestExecuteClientCancelKillsRemovesAndReleasesSlot(t *testing.T) {
	state := &mockDockerState{
		waitDelay: 2 * time.Second,
	}
	cfg := baseTestConfig("http://docker.mock")
	cfg.MaxConcurrency = 1
	exec := NewSandboxExecutor(cfg, newMockDockerClient(state))

	ctx, cancel := context.WithTimeout(context.Background(), 80*time.Millisecond)
	defer cancel()
	_, err := exec.Execute(ctx, &ExecuteRequest{
		Runtime:      "python",
		InlineScript: "import time; time.sleep(5)",
	})
	if err == nil {
		t.Fatalf("expected error on client context cancel")
	}
	if len(exec.sem) != 0 {
		t.Fatalf("expected semaphore slot released, len=%d", len(exec.sem))
	}
	state.mu.Lock()
	killed := len(state.killedIDs)
	removed := len(state.removedIDs)
	state.mu.Unlock()
	if killed == 0 || removed == 0 {
		t.Fatalf("expected kill and remove on client cancel, killed=%d removed=%d", killed, removed)
	}
}

func TestExecuteRemoveRetriesAndSweepOrphansCleanup(t *testing.T) {
	// 1. Synchronous remove fails once; background retry succeeds without blocking Execute response.
	state := &mockDockerState{
		rawLogs:                 makeMuxLogFrame(2, "ok"),
		removeFailuresRemaining: 1,
	}
	cfg := baseTestConfig("http://docker.mock")
	exec := NewSandboxExecutor(cfg, newMockDockerClient(state))
	exec.removeRetryBackoff = 5 * time.Millisecond

	_, err := exec.Execute(context.Background(), &ExecuteRequest{
		Runtime:      "python",
		InlineScript: "print(1)",
	})
	if err != nil {
		t.Fatalf("Execute failed: %v", err)
	}
	deadline := time.Now().Add(500 * time.Millisecond)
	for time.Now().Before(deadline) {
		state.mu.Lock()
		removed := len(state.removedIDs)
		state.mu.Unlock()
		if removed == 1 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	state.mu.Lock()
	removed := len(state.removedIDs)
	state.mu.Unlock()
	if removed != 1 {
		t.Fatalf("expected background retry to remove container, removed=%d", removed)
	}

	// 2. Persistent failure (1 sync + 2 background retries fail) stays in pendingRemoves and is cleaned by SweepOrphans.
	state.mu.Lock()
	state.removeFailuresRemaining = 3
	state.mu.Unlock()
	_, err = exec.Execute(context.Background(), &ExecuteRequest{
		Runtime:      "python",
		InlineScript: "print(2)",
	})
	if err != nil {
		t.Fatalf("Execute failed: %v", err)
	}
	// Wait for background retries to finish exhausting the 3 failures.
	bgDeadline := time.Now().Add(500 * time.Millisecond)
	for time.Now().Before(bgDeadline) {
		state.mu.Lock()
		rem := state.removeFailuresRemaining
		state.mu.Unlock()
		if rem == 0 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if exec.Metrics().removeFailures.Load() != 2 {
		t.Fatalf("expected removeFailures=2, got %d", exec.Metrics().removeFailures.Load())
	}
	swept := exec.SweepOrphans(context.Background())
	if swept != 1 {
		t.Fatalf("expected SweepOrphans to clean up pending failed removal, swept=%d", swept)
	}
}

func TestSweepOrphansDoesNotKillRunningSiblingContainerButCleansOldExited(t *testing.T) {
	now := time.Now().Unix()
	state := &mockDockerState{
		listedContainers: []ContainerSummary{
			{ID: "sibling_running", State: "running", Created: now - 5, Labels: map[string]string{"athena.sandbox.managed": "true"}},
			{ID: "old_exited", State: "exited", Created: now - 60, Labels: map[string]string{"athena.sandbox.managed": "true"}},
		},
	}
	exec := NewSandboxExecutor(baseTestConfig("http://docker.mock"), newMockDockerClient(state))
	removed := exec.SweepOrphans(context.Background())
	if removed != 1 {
		t.Fatalf("expected only old_exited to be removed, got %d", removed)
	}
	state.mu.Lock()
	defer state.mu.Unlock()
	if len(state.removedIDs) != 1 || state.removedIDs[0] != "old_exited" {
		t.Fatalf("expected [old_exited] removed, got %v", state.removedIDs)
	}
}

func TestExecuteRejectsWhenRequiredOCIRuntimeMissing(t *testing.T) {
	state := &mockDockerState{
		runtimes: []string{"runc"},
	}
	cfg := baseTestConfig("http://docker.mock")
	cfg.OCIRuntime = "runsc"
	cfg.RequireOCIRuntime = true
	exec := NewSandboxExecutor(cfg, newMockDockerClient(state))

	_, err := exec.Execute(context.Background(), &ExecuteRequest{
		Runtime:      "python",
		InlineScript: "print(1)",
	})
	if !errors.Is(err, ErrRuntimeUnavailable) {
		t.Fatalf("expected ErrRuntimeUnavailable when runsc missing, got %v", err)
	}
}

func TestExecuteDetectsOOMKilledAndStagingFailed(t *testing.T) {
	// 1. OOMKilled
	oomState := &mockDockerState{
		waitStatusCode: 137,
		oomKilled:      true,
		rawLogs:        makeMuxLogFrame(2, ""),
	}
	execOOM := NewSandboxExecutor(baseTestConfig("http://docker.mock"), newMockDockerClient(oomState))
	resp, err := execOOM.Execute(context.Background(), &ExecuteRequest{
		Runtime:      "python",
		InlineScript: "x = bytearray(10**9)",
	})
	if err != nil {
		t.Fatalf("Execute OOM failed: %v", err)
	}
	if !resp.OOMKilled || resp.TerminationReason != "oom_killed" {
		t.Fatalf("expected OOMKilled=true and termination_reason=oom_killed, got %+v", resp)
	}

	// 2. Staging failed (exit 125 + sandbox_staging_failed:)
	stageState := &mockDockerState{
		waitStatusCode: 125,
		rawLogs:        makeMuxLogFrame(2, "sandbox_staging_failed: failed to copy input files into /workspace\n"),
	}
	execStage := NewSandboxExecutor(baseTestConfig("http://docker.mock"), newMockDockerClient(stageState))
	respStage, err := execStage.Execute(context.Background(), &ExecuteRequest{
		Runtime:      "python",
		InlineScript: "print(1)",
	})
	if err != nil {
		t.Fatalf("Execute staging_failed failed: %v", err)
	}
	if respStage.TerminationReason != "staging_failed" || respStage.ExitCode != 125 {
		t.Fatalf("expected termination_reason=staging_failed exit=125, got %+v", respStage)
	}
}

func TestExecuteAcquiresConcurrencySlotBeforeDecodingAndBuildingArchive(t *testing.T) {
	cases := []struct {
		name string
		req  ExecuteRequest
	}{
		{
			name: "invalid base64",
			req: ExecuteRequest{
				Runtime:          "python",
				Entrypoint:       "scripts/run.py",
				PackageZipBase64: "not-base64!!",
			},
		},
		{
			name: "invalid zip archive",
			req: ExecuteRequest{
				Runtime:          "python",
				Entrypoint:       "scripts/run.py",
				PackageZipBase64: base64.StdEncoding.EncodeToString([]byte("not-a-zip")),
			},
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			cfg := baseTestConfig("http://docker.mock")
			cfg.MaxConcurrency = 1
			cfg.ConcurrencyWait = 40 * time.Millisecond
			exec := NewSandboxExecutor(cfg, newMockDockerClient(&mockDockerState{}))
			exec.sem <- struct{}{}

			_, err := exec.Execute(context.Background(), &tc.req)
			if !errors.Is(err, ErrBusy) {
				t.Fatalf("expected ErrBusy while concurrency slot is held, got %v", err)
			}

			<-exec.sem
			_, err = exec.Execute(context.Background(), &tc.req)
			if !errors.Is(err, ErrInvalidRequest) {
				t.Fatalf("expected ErrInvalidRequest after slot is released, got %v", err)
			}
		})
	}
}

func TestExecuteClearsRequestPayloadBeforeReturning(t *testing.T) {
	state := &mockDockerState{rawLogs: makeMuxLogFrame(2, "ok")}
	exec := NewSandboxExecutor(baseTestConfig("http://docker.mock"), newMockDockerClient(state))
	req := &ExecuteRequest{
		ExecutionID:  "exec_clear",
		Runtime:      "python",
		InlineScript: "print('clear me')",
		InputFiles: []InputFile{{
			Filename:      "input.txt",
			ContentBase64: base64.StdEncoding.EncodeToString([]byte("secret")),
		}},
	}
	if _, err := exec.Execute(context.Background(), req); err != nil {
		t.Fatalf("Execute failed: %v", err)
	}
	if req.ExecutionID != "" || req.Runtime != "" || req.InlineScript != "" || req.InputFiles != nil {
		t.Fatalf("expected request payload to be cleared, got %+v", req)
	}
}
