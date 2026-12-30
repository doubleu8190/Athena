package main

import (
	"archive/tar"
	"archive/zip"
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"os"
	"path"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"
)

var (
	ErrInvalidRequest = errors.New("sandbox_request_invalid")
	ErrBusy           = errors.New("sandbox_busy")
	ErrCancelled      = errors.New("sandbox_cancelled")
)

const (
	maxInlineScriptBytes    = 64 * 1024
	maxZipUncompressedBytes = 100 * 1024 * 1024
	maxZipEntryCount        = 500
	maxZipRawEntries        = 4096
	maxZipSingleFileBytes   = 25 * 1024 * 1024
	maxInputTotalBytes      = 50 * 1024 * 1024
	maxEnvParamsBytes       = 64 * 1024
)

type InputFile struct {
	Filename      string `json:"filename"`
	ContentBase64 string `json:"content_base64"`
}

type ExecuteRequest struct {
	ExecutionID      string      `json:"execution_id"`
	IdempotencyKey   string      `json:"idempotency_key,omitempty"`
	Runtime          string      `json:"runtime"`
	Entrypoint       string      `json:"entrypoint"`
	PackageZipBase64 string      `json:"package_zip_base64"`
	InlineScript     string      `json:"inline_script"`
	ParametersJSON   string      `json:"parameters_json"`
	TimeoutSeconds   int         `json:"timeout_seconds"`
	InputFiles       []InputFile `json:"input_files"`
}

type ArtifactFile struct {
	Filename      string `json:"filename"`
	ContentBase64 string `json:"content_base64"`
	SizeBytes     int64  `json:"size_bytes"`
}

type ExecuteResponse struct {
	ExecutionID        string         `json:"execution_id"`
	ExitCode           int64          `json:"exit_code"`
	TimedOut           bool           `json:"timed_out"`
	OOMKilled          bool           `json:"oom_killed,omitempty"`
	TerminationReason  string         `json:"termination_reason,omitempty"`
	Output             string         `json:"output"`
	Truncated          bool           `json:"truncated"`
	Artifacts          []ArtifactFile `json:"artifacts"`
	ArtifactsTruncated bool           `json:"artifacts_truncated,omitempty"`
	Warnings           []string       `json:"warnings,omitempty"`
}

func (r ExecuteResponse) outcomeLabel() string {
	switch {
	case r.OOMKilled:
		return "oom"
	case r.TerminationReason == "staging_failed":
		return "staging_failed"
	case r.TimedOut:
		return "timeout"
	default:
		return "ok"
	}
}

type activeExecution struct {
	mu          sync.Mutex
	cancel      context.CancelFunc
	containerID string
	cancelled   bool
}

func (a *activeExecution) isCancelled() bool {
	if a == nil {
		return false
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.cancelled
}

type SandboxExecutor struct {
	cfg                Config
	docker             DockerClient
	sem                chan struct{}
	metrics            *GatewayMetrics
	admission          *AdmissionController
	removeRetryBackoff time.Duration

	activeMu    sync.Mutex
	activeExecs map[string]*activeExecution

	pendingMu      sync.Mutex
	pendingRemoves map[string]struct{}

	runtimeMu        sync.Mutex
	runtimeCheckedAt time.Time
	runtimeErr       error

	idempotency *IdempotencyStore
}

func NewSandboxExecutor(cfg Config, docker DockerClient) *SandboxExecutor {
	cfg = cfg.withDefaults()
	metrics := NewGatewayMetrics()
	return &SandboxExecutor{
		cfg:                cfg,
		docker:             docker,
		sem:                make(chan struct{}, cfg.MaxConcurrency),
		metrics:            metrics,
		admission:          NewAdmissionController(cfg.MaxInflightRequests, cfg.MaxInflightBytes, metrics),
		removeRetryBackoff: 200 * time.Millisecond,
		activeExecs:        make(map[string]*activeExecution),
		pendingRemoves:     make(map[string]struct{}),
		idempotency:        NewIdempotencyStoreWithOptions(cfg.IdempotencyStoreDir, cfg.IdempotencyTTL, cfg.IdempotencyMaxEntries, cfg.IdempotencyMaxBytes, metrics),
	}
}

func (e *SandboxExecutor) Admission() *AdmissionController { return e.admission }
func (e *SandboxExecutor) Metrics() *GatewayMetrics        { return e.metrics }
func (e *SandboxExecutor) Idempotency() *IdempotencyStore  { return e.idempotency }

// CheckRuntime verifies that the configured OCI runtime (e.g. runsc) is registered
// on the Docker daemon when RequireOCIRuntime is enabled. Results are cached briefly (10s).
func (e *SandboxExecutor) CheckRuntime(ctx context.Context) error {
	if !e.cfg.RequireOCIRuntime {
		return nil
	}
	if strings.TrimSpace(e.cfg.OCIRuntime) == "" {
		return fmt.Errorf("%w: SANDBOX_OCI_RUNTIME is empty", ErrRuntimeUnavailable)
	}

	e.runtimeMu.Lock()
	if !e.runtimeCheckedAt.IsZero() && time.Since(e.runtimeCheckedAt) < 10*time.Second {
		cachedErr := e.runtimeErr
		e.runtimeMu.Unlock()
		return cachedErr
	}
	e.runtimeMu.Unlock()

	checkCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
	info, err := e.docker.GetInfo(checkCtx)
	cancel()

	var checkErr error
	if err != nil {
		checkErr = fmt.Errorf("%w: %v", ErrRuntimeUnavailable, err)
	} else if _, ok := info.Runtimes[e.cfg.OCIRuntime]; !ok {
		checkErr = fmt.Errorf("%w: oci runtime %q not available on docker daemon", ErrRuntimeUnavailable, e.cfg.OCIRuntime)
	}

	e.runtimeMu.Lock()
	e.runtimeCheckedAt = time.Now()
	e.runtimeErr = checkErr
	e.runtimeMu.Unlock()
	return checkErr
}

func stageCtx(parent context.Context, maxDur time.Duration) (context.Context, context.CancelFunc) {
	if maxDur <= 0 {
		return context.WithCancel(parent)
	}
	return context.WithTimeout(parent, maxDur)
}

func (e *SandboxExecutor) acquireSlot(ctx, execCtx context.Context) (func(), int64, error) {
	queueStart := time.Now()
	acquireTimer := time.NewTimer(e.cfg.ConcurrencyWait)
	defer acquireTimer.Stop()

	select {
	case e.sem <- struct{}{}:
		e.metrics.activeContainers.Add(1)
		release := func() {
			e.metrics.activeContainers.Add(-1)
			<-e.sem
		}
		return release, time.Since(queueStart).Milliseconds(), nil
	case <-acquireTimer.C:
		return nil, time.Since(queueStart).Milliseconds(), ErrBusy
	case <-execCtx.Done():
		if errors.Is(execCtx.Err(), context.DeadlineExceeded) && ctx.Err() == nil {
			return nil, time.Since(queueStart).Milliseconds(), ErrBusy
		}
		return nil, time.Since(queueStart).Milliseconds(), execCtx.Err()
	}
}

func (e *SandboxExecutor) Execute(ctx context.Context, req *ExecuteRequest) (ExecuteResponse, error) {
	startAll := time.Now()
	var timings execTimings
	if req == nil {
		return ExecuteResponse{}, fmt.Errorf("%w: empty request", ErrInvalidRequest)
	}
	defer func() { *req = ExecuteRequest{} }()

	execIDForLog := strings.TrimSpace(req.ExecutionID)
	outcome := "error"
	var exitCodeForLog int64 = -1

	defer func() {
		timings.totalMs = time.Since(startAll).Milliseconds()
		log.Printf(
			"sandbox_exec_summary execution_id=%s status=%s exit_code=%d queue_ms=%d create_ms=%d put_ms=%d attach_ms=%d start_ms=%d run_ms=%d collect_ms=%d remove_ms=%d total_ms=%d tar_bytes=%d log_bytes=%d artifact_count=%d",
			execIDForLog, outcome, exitCodeForLog,
			timings.queueMs, timings.createMs, timings.putMs, timings.attachMs,
			timings.startMs, timings.runMs, timings.collectMs, timings.removeMs, timings.totalMs,
			timings.tarBytes, timings.logBytes, timings.artifactCount,
		)
	}()

	if err := e.CheckRuntime(ctx); err != nil {
		outcome = "runtime_unavailable"
		return ExecuteResponse{}, err
	}

	plan, err := e.planRequest(*req)
	*req = ExecuteRequest{}
	if err != nil {
		outcome = "invalid"
		return ExecuteResponse{}, err
	}
	execIDForLog = plan.executionID

	execCtx, cancelExec := context.WithDeadline(ctx, time.Now().Add(plan.timeout+e.cfg.LifecycleOverhead))
	defer cancelExec()

	active := &activeExecution{cancel: cancelExec}
	e.activeMu.Lock()
	e.activeExecs[plan.executionID] = active
	e.activeMu.Unlock()
	defer func() {
		e.activeMu.Lock()
		if e.activeExecs[plan.executionID] == active {
			delete(e.activeExecs, plan.executionID)
		}
		e.activeMu.Unlock()
	}()

	// Acquire a concurrency slot before decoding payloads and building the staging archive.
	releaseSlot, queueMs, err := e.acquireSlot(ctx, execCtx)
	timings.queueMs = queueMs
	if err != nil {
		if errors.Is(err, ErrBusy) {
			outcome = "busy"
		} else if active.isCancelled() || errors.Is(execCtx.Err(), context.Canceled) {
			outcome = "cancelled"
			return ExecuteResponse{}, ErrCancelled
		}
		return ExecuteResponse{}, err
	}
	defer releaseSlot()

	if err := plan.decodePayloads(); err != nil {
		outcome = "invalid"
		return ExecuteResponse{}, err
	}

	tarBytes, effectiveEntrypoint, err := buildWorkspaceTar(&plan)
	if err != nil {
		outcome = "invalid"
		return ExecuteResponse{}, err
	}
	timings.tarBytes = len(tarBytes)
	if int64(len(tarBytes)) > e.cfg.MaxStagingBytes {
		outcome = "invalid"
		return ExecuteResponse{}, fmt.Errorf("%w: staging archive exceeds %d bytes", ErrInvalidRequest, e.cfg.MaxStagingBytes)
	}

	execID, timeout := plan.executionID, plan.timeout
	spec := e.buildContainerSpec(&plan, effectiveEntrypoint)
	plan = execPlan{}

	createStart := time.Now()
	createCtx, cancelCreate := stageCtx(execCtx, 15*time.Second)
	containerID, err := e.docker.CreateContainer(createCtx, buildContainerName(execID), spec)
	cancelCreate()
	timings.createMs = time.Since(createStart).Milliseconds()
	if err != nil {
		if active.isCancelled() || errors.Is(execCtx.Err(), context.Canceled) {
			outcome = "cancelled"
			return ExecuteResponse{}, ErrCancelled
		}
		return ExecuteResponse{}, err
	}
	active.mu.Lock()
	active.containerID = containerID
	alreadyCancelled := active.cancelled
	active.mu.Unlock()
	defer func() {
		rmStart := time.Now()
		rmCtx, cancelRm := context.WithTimeout(context.Background(), 5*time.Second)
		rmErr := e.docker.RemoveContainer(rmCtx, containerID)
		cancelRm()
		if rmErr != nil {
			e.metrics.removeFailures.Add(1)
			e.pendingMu.Lock()
			e.pendingRemoves[containerID] = struct{}{}
			e.pendingMu.Unlock()
			log.Printf("sandbox_gc_remove_failed container_id=%s err=%v", containerID, rmErr)
			go e.retryRemoveBackground(containerID)
		}
		timings.removeMs = time.Since(rmStart).Milliseconds()
	}()
	if alreadyCancelled {
		e.killContainerIndependent(containerID)
		outcome = "cancelled"
		return ExecuteResponse{}, ErrCancelled
	}

	putStart := time.Now()
	putCtx, cancelPut := stageCtx(execCtx, 30*time.Second)
	err = e.docker.PutArchive(putCtx, containerID, "/sandbox-in", bytes.NewReader(tarBytes))
	cancelPut()
	timings.putMs = time.Since(putStart).Milliseconds()
	tarBytes = nil
	if err != nil {
		return ExecuteResponse{}, err
	}

	attachStart := time.Now()
	attachCtx, cancelAttach := context.WithCancel(execCtx)
	defer cancelAttach()
	attachStream, err := e.docker.AttachContainer(attachCtx, containerID, e.cfg.AttachTimeout)
	timings.attachMs = time.Since(attachStart).Milliseconds()
	if err != nil {
		return ExecuteResponse{}, err
	}
	defer attachStream.Close()

	attachDone := make(chan attachResult, 1)
	maxStdoutTarBytes := e.cfg.MaxArtifactsTotalByte + 2*1024*1024
	go func() {
		attachDone <- demuxAttachStream(
			attachStream,
			e.cfg.MaxOutputBytes,
			e.cfg.MaxLogStreamBytes,
			maxStdoutTarBytes,
			func() {
				e.metrics.logLimitKills.Add(1)
				log.Printf("sandbox_log_limit_exceeded execution_id=%s container_id=%s limit=%d", execID, containerID, e.cfg.MaxLogStreamBytes)
				go e.killContainerIndependent(containerID)
			},
		)
	}()
	abortAttach := func() {
		cancelAttach()
		_ = attachStream.Close()
		<-attachDone
	}

	startStage := time.Now()
	startCtx, cancelStart := stageCtx(execCtx, 15*time.Second)
	err = e.docker.StartContainer(startCtx, containerID)
	cancelStart()
	timings.startMs = time.Since(startStage).Milliseconds()
	if err != nil {
		abortAttach()
		return ExecuteResponse{}, err
	}

	runStart := time.Now()
	waitCtx, cancelWait := stageCtx(execCtx, timeout)
	statusCode, waitErr := e.docker.WaitContainer(waitCtx, containerID)
	cancelWait()
	timings.runMs = time.Since(runStart).Milliseconds()

	timedOut := false
	if waitErr != nil {
		if errors.Is(waitErr, context.DeadlineExceeded) && ctx.Err() == nil && !active.isCancelled() {
			timedOut = true
			statusCode = -1
			e.killContainerIndependent(containerID)
		} else {
			e.killContainerIndependent(containerID)
			abortAttach()
			if active.isCancelled() || errors.Is(execCtx.Err(), context.Canceled) {
				outcome = "cancelled"
				return ExecuteResponse{}, ErrCancelled
			}
			return ExecuteResponse{}, waitErr
		}
	}

	var attached attachResult
	drainTimer := time.NewTimer(3 * time.Second)
	select {
	case attached = <-attachDone:
		drainTimer.Stop()
	case <-drainTimer.C:
		cancelAttach()
		_ = attachStream.Close()
		attached = <-attachDone
	}
	timings.logBytes = attached.totalLogBytes

	output, logTruncated := attached.logs, attached.logTruncated
	if output == "" && attached.err != nil && !attached.logLimitExceeded {
		logCtx, cancelLog := context.WithTimeout(context.Background(), 5*time.Second)
		fallbackOut, fallbackTrunc, logErr := e.docker.GetLogs(logCtx, containerID, e.cfg.MaxOutputBytes)
		cancelLog()
		if logErr != nil {
			log.Printf("sandbox_logs_failed execution_id=%s container_id=%s err=%v", execID, containerID, logErr)
		} else {
			output, logTruncated = fallbackOut, fallbackTrunc
		}
	}

	var oomKilled bool
	var terminationReason string
	var warnings []string

	switch {
	case attached.logLimitExceeded:
		terminationReason = "log_limit_exceeded"
		warnings = append(warnings, "log_limit_exceeded")
	case timedOut:
		terminationReason = "timeout"
	case statusCode != 0:
		inspectCtx, cancelInspect := context.WithTimeout(context.Background(), 3*time.Second)
		inspect, inspectErr := e.docker.InspectContainer(inspectCtx, containerID)
		cancelInspect()
		if inspectErr == nil && inspect.State.OOMKilled {
			oomKilled = true
			terminationReason = "oom_killed"
			warnings = append(warnings, "oom_killed")
		} else if statusCode == 125 && strings.Contains(output, "sandbox_staging_failed:") {
			terminationReason = "staging_failed"
			warnings = append(warnings, "staging_failed")
		}
	}

	artifacts := []ArtifactFile{}
	var artifactsTruncated bool

	collectStart := time.Now()
	if !timedOut && !oomKilled && !attached.logLimitExceeded && terminationReason != "staging_failed" && len(attached.stdoutTar) > 0 {
		extracted, trunc, parseWarnings, artErr := extractArtifactsFromTar(
			bytes.NewReader(attached.stdoutTar),
			e.cfg.MaxArtifactFiles,
			e.cfg.MaxArtifactFileBytes,
			e.cfg.MaxArtifactsTotalByte,
		)
		if artErr != nil {
			log.Printf("sandbox_artifacts_parse_failed execution_id=%s err=%v", execID, artErr)
			warnings = append(warnings, "artifacts_parse_failed")
		}
		if extracted != nil {
			artifacts = extracted
		}
		artifactsTruncated = trunc || attached.stdoutOverflow
		warnings = append(warnings, parseWarnings...)
	}
	timings.collectMs = time.Since(collectStart).Milliseconds()
	timings.artifactCount = len(artifacts)
	exitCodeForLog = statusCode

	resp := ExecuteResponse{
		ExecutionID:        execID,
		ExitCode:           statusCode,
		TimedOut:           timedOut,
		OOMKilled:          oomKilled,
		TerminationReason:  terminationReason,
		Output:             output,
		Truncated:          logTruncated,
		Artifacts:          artifacts,
		ArtifactsTruncated: artifactsTruncated,
		Warnings:           warnings,
	}
	outcome = resp.outcomeLabel()
	return resp, nil
}

func (e *SandboxExecutor) Cancel(ctx context.Context, executionID string) (bool, error) {
	execID := strings.TrimSpace(executionID)
	if !isSafeIdentifier(execID) {
		return false, fmt.Errorf("%w: invalid execution_id", ErrInvalidRequest)
	}

	e.activeMu.Lock()
	active := e.activeExecs[execID]
	e.activeMu.Unlock()
	if active != nil {
		active.mu.Lock()
		active.cancelled = true
		cancelFn := active.cancel
		containerID := active.containerID
		active.mu.Unlock()
		if cancelFn != nil {
			cancelFn()
		}
		if containerID != "" {
			e.killContainerIndependent(containerID)
		}
		return true, nil
	}

	listCtx, cancelList := context.WithTimeout(ctx, 5*time.Second)
	containers, err := e.docker.ListSandboxContainers(listCtx)
	cancelList()
	if err != nil {
		return false, err
	}
	killed := false
	for _, c := range containers {
		if c.Labels["athena.execution_id"] != execID {
			continue
		}
		if c.State == "exited" || c.State == "dead" {
			continue
		}
		e.killContainerIndependent(c.ID)
		killed = true
	}
	return killed, nil
}

func (e *SandboxExecutor) killContainerIndependent(containerID string) {
	killCtx, cancelKill := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancelKill()
	if killErr := e.docker.KillContainer(killCtx, containerID); killErr != nil {
		log.Printf("sandbox_kill_failed container_id=%s err=%v", containerID, killErr)
	}
}

func (e *SandboxExecutor) tryRemoveTracked(ctx context.Context, containerID string, countFailure bool, logMsg string, args ...any) bool {
	rmCtx, cancelRm := context.WithTimeout(ctx, 10*time.Second)
	err := e.docker.RemoveContainer(rmCtx, containerID)
	cancelRm()
	if err == nil {
		e.metrics.orphansRemoved.Add(1)
		e.pendingMu.Lock()
		delete(e.pendingRemoves, containerID)
		e.pendingMu.Unlock()
		return true
	}
	if countFailure {
		e.metrics.orphansRemoveFailed.Add(1)
	}
	log.Printf(logMsg, append(args, err)...)
	return false
}

func (e *SandboxExecutor) retryRemoveBackground(containerID string) {
	for attempt := 0; attempt < 2; attempt++ {
		if backoff := e.removeRetryBackoff * time.Duration(1<<attempt); backoff > 0 {
			time.Sleep(backoff)
		}
		if e.tryRemoveTracked(context.Background(), containerID, false, "sandbox_gc_bg_remove_failed container_id=%s attempt=%d err=%v", containerID, attempt+1) {
			return
		}
	}
}

func (e *SandboxExecutor) SweepOrphans(ctx context.Context) int {
	removed := 0

	// 1. Retry any previously failed container removals.
	e.pendingMu.Lock()
	pendingIDs := make([]string, 0, len(e.pendingRemoves))
	for id := range e.pendingRemoves {
		pendingIDs = append(pendingIDs, id)
	}
	e.pendingMu.Unlock()

	for _, id := range pendingIDs {
		if e.tryRemoveTracked(ctx, id, true, "sandbox_gc_pending_remove_failed container_id=%s err=%v", id) {
			removed++
		}
	}

	// 2. Sweep managed containers from Docker daemon (never force-kill fresh running containers
	//    that may belong to sibling gateway replicas sharing the same Docker daemon).
	listCtx, cancelList := context.WithTimeout(ctx, 10*time.Second)
	containers, err := e.docker.ListSandboxContainers(listCtx)
	cancelList()
	if err != nil {
		log.Printf("sandbox_gc_list_failed err=%v", err)
		return removed
	}

	now := time.Now().Unix()
	cutoff := now - (int64(e.cfg.MaxTimeout.Seconds()+e.cfg.LifecycleOverhead.Seconds()) + 60)
	exitedCutoff := now - 30
	for _, c := range containers {
		createdAt := c.Created
		if raw, ok := c.Labels["athena.created_at"]; ok {
			if parsed, parseErr := strconv.ParseInt(raw, 10, 64); parseErr == nil && parsed > 0 {
				createdAt = parsed
			}
		}
		isExpired := createdAt > 0 && createdAt < cutoff
		isDeadExited := (c.State == "exited" || c.State == "dead") && createdAt > 0 && createdAt < exitedCutoff
		if (isExpired || isDeadExited) && e.tryRemoveTracked(ctx, c.ID, true, "sandbox_gc_orphan_remove_failed container_id=%s err=%v", c.ID) {
			removed++
		}
	}
	return removed
}

type stagedInputFile struct {
	filename      string
	contentBase64 string
	content       []byte
}

type execPlan struct {
	executionID      string
	runtime          string
	entrypoint       string
	hasPackage       bool
	packageZipBase64 string
	packageZip       []byte
	inlineScript     string
	parametersJSON   string
	timeout          time.Duration
	inputFiles       []stagedInputFile
}

func (e *SandboxExecutor) planRequest(req ExecuteRequest) (execPlan, error) {
	execID := strings.TrimSpace(req.ExecutionID)
	if execID == "" {
		execID = "sbxexec_" + randomHex(8)
	}
	if !isSafeIdentifier(execID) {
		return execPlan{}, fmt.Errorf("%w: invalid execution_id", ErrInvalidRequest)
	}

	rt := strings.ToLower(strings.TrimSpace(req.Runtime))
	if rt == "" {
		rt = "auto"
	}
	switch rt {
	case "python", "bash", "sh", "node", "auto":
	default:
		return execPlan{}, fmt.Errorf("%w: unsupported runtime %q", ErrInvalidRequest, rt)
	}

	hasPackage := strings.TrimSpace(req.PackageZipBase64) != ""
	hasInline := req.InlineScript != ""
	if hasPackage == hasInline {
		return execPlan{}, fmt.Errorf("%w: specify exactly one of package_zip_base64 or inline_script", ErrInvalidRequest)
	}

	entrypoint := ""
	if hasPackage {
		cleanEntrypoint, err := validateRelativePath(strings.TrimSpace(req.Entrypoint))
		if err != nil {
			return execPlan{}, fmt.Errorf("%w: invalid entrypoint", ErrInvalidRequest)
		}
		entrypoint = cleanEntrypoint
	} else if len(req.InlineScript) > maxInlineScriptBytes {
		return execPlan{}, fmt.Errorf("%w: inline_script exceeds %d bytes", ErrInvalidRequest, maxInlineScriptBytes)
	}

	paramsJSON := strings.TrimSpace(req.ParametersJSON)
	if paramsJSON == "" {
		paramsJSON = "{}"
	} else if !json.Valid([]byte(paramsJSON)) {
		return execPlan{}, fmt.Errorf("%w: parameters_json must be valid JSON", ErrInvalidRequest)
	}

	timeout := e.cfg.DefaultTimeout
	if req.TimeoutSeconds > 0 {
		timeout = min(time.Duration(req.TimeoutSeconds)*time.Second, e.cfg.MaxTimeout)
	}

	inputs := make([]stagedInputFile, 0, len(req.InputFiles))
	inputDeduper := newFilenameDeduper(len(req.InputFiles))
	for _, f := range req.InputFiles {
		safeName, err := sanitizeFlatFilename(f.Filename)
		if err != nil {
			return execPlan{}, fmt.Errorf("%w: invalid input filename %q", ErrInvalidRequest, f.Filename)
		}
		inputs = append(inputs, stagedInputFile{
			filename:      inputDeduper.dedupe(safeName),
			contentBase64: f.ContentBase64,
		})
	}

	return execPlan{
		executionID:      execID,
		runtime:          rt,
		entrypoint:       entrypoint,
		hasPackage:       hasPackage,
		packageZipBase64: req.PackageZipBase64,
		inlineScript:     req.InlineScript,
		parametersJSON:   paramsJSON,
		timeout:          timeout,
		inputFiles:       inputs,
	}, nil
}

func (p *execPlan) decodePayloads() error {
	if p.hasPackage {
		decoded, err := base64.StdEncoding.DecodeString(strings.TrimSpace(p.packageZipBase64))
		p.packageZipBase64 = ""
		if err != nil || len(decoded) == 0 {
			return fmt.Errorf("%w: invalid package_zip_base64", ErrInvalidRequest)
		}
		p.packageZip = decoded
	}

	var totalInputBytes int64
	for i := range p.inputFiles {
		content, err := base64.StdEncoding.DecodeString(strings.TrimSpace(p.inputFiles[i].contentBase64))
		p.inputFiles[i].contentBase64 = ""
		if err != nil {
			return fmt.Errorf("%w: invalid base64 for input file %q", ErrInvalidRequest, p.inputFiles[i].filename)
		}
		totalInputBytes += int64(len(content))
		if totalInputBytes > maxInputTotalBytes {
			return fmt.Errorf("%w: input files exceed limit", ErrInvalidRequest)
		}
		p.inputFiles[i].content = content
	}
	return nil
}

func (e *SandboxExecutor) buildContainerSpec(plan *execPlan, effectiveEntrypoint string) ContainerCreateRequest {
	envParams := plan.parametersJSON
	if len(envParams) > maxEnvParamsBytes {
		envParams = "{}"
	}

	memoryBytes := e.cfg.MemoryMB * 1024 * 1024
	fsizeBytes := e.cfg.FSizeMB * 1024 * 1024
	workspaceMB := e.cfg.WorkspaceMB
	if workspaceMB <= 0 {
		workspaceMB = 256
	}

	logCfg := &LogConfig{Type: e.cfg.LogDriver}
	if e.cfg.LogDriver != "none" {
		logCfg.Config = map[string]string{
			"max-size": e.cfg.LogMaxSize,
			"max-file": e.cfg.LogMaxFile,
		}
	}

	return ContainerCreateRequest{
		Image:           e.cfg.RuntimeImage,
		User:            "1000:1000",
		WorkingDir:      "/workspace",
		NetworkDisabled: true,
		Env: []string{
			"ATHENA_SANDBOX_RUNTIME=" + plan.runtime,
			"ATHENA_SANDBOX_ENTRYPOINT=" + effectiveEntrypoint,
			"ATHENA_SKILL_WORK_DIR=/workspace",
			"ATHENA_SANDBOX_PARAMS_FILE=/workspace/params.json",
			"ATHENA_SANDBOX_INPUT_DIR=/workspace/inputs",
			"ATHENA_SANDBOX_OUTPUT_DIR=/workspace/outputs",
			"ATHENA_SANDBOX_MAX_ARTIFACT_FILES=" + strconv.Itoa(e.cfg.MaxArtifactFiles),
			"ATHENA_SANDBOX_MAX_ARTIFACT_FILE_BYTES=" + strconv.FormatInt(e.cfg.MaxArtifactFileBytes, 10),
			"ATHENA_SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES=" + strconv.FormatInt(e.cfg.MaxArtifactsTotalByte, 10),
			"ATHENA_SKILL_PARAMETERS=" + envParams,
		},
		Labels: map[string]string{
			"athena.sandbox":         "true",
			"athena.sandbox.managed": "true",
			"athena.execution_id":    plan.executionID,
			"athena.created_at":      strconv.FormatInt(time.Now().Unix(), 10),
		},
		Volumes: map[string]struct{}{"/sandbox-in": {}},
		HostConfig: HostConfig{
			NetworkMode:    "none",
			ReadonlyRootfs: true,
			CapDrop:        []string{"ALL"},
			SecurityOpt:    []string{"no-new-privileges:true"},
			Tmpfs: map[string]string{
				"/workspace": fmt.Sprintf("rw,exec,nosuid,nodev,size=%dm,uid=1000,gid=1000,mode=0755", workspaceMB),
				"/tmp":       fmt.Sprintf("rw,nosuid,nodev,size=%dm,uid=1000,gid=1000,mode=1777", e.cfg.TmpfsMB),
			},
			Memory:     memoryBytes,
			MemorySwap: memoryBytes,
			NanoCpus:   int64(e.cfg.CPUs * 1e9),
			PidsLimit:  e.cfg.PidsLimit,
			Ulimits: []Ulimit{
				{Name: "fsize", Soft: fsizeBytes, Hard: fsizeBytes},
				{Name: "nofile", Soft: e.cfg.NoFile, Hard: e.cfg.NoFile},
				{Name: "nproc", Soft: e.cfg.PidsLimit, Hard: e.cfg.PidsLimit},
			},
			Runtime:   e.cfg.OCIRuntime,
			LogConfig: logCfg,
		},
	}
}

func buildWorkspaceTar(plan *execPlan) ([]byte, string, error) {
	var buf bytes.Buffer
	tw := tar.NewWriter(&buf)
	now := time.Now()

	writeDir := func(name string) error {
		return tw.WriteHeader(&tar.Header{
			Typeflag: tar.TypeDir,
			Name:     strings.TrimSuffix(name, "/") + "/",
			Mode:     0555,
			Uname:    "root",
			Gname:    "root",
			ModTime:  now,
		})
	}
	writeFile := func(name string, mode int64, data []byte) error {
		if err := tw.WriteHeader(&tar.Header{
			Typeflag: tar.TypeReg,
			Name:     name,
			Size:     int64(len(data)),
			Mode:     mode,
			Uname:    "root",
			Gname:    "root",
			ModTime:  now,
		}); err != nil {
			return err
		}
		_, err := tw.Write(data)
		return err
	}

	if err := writeDir("inputs"); err != nil {
		return nil, "", err
	}
	if err := writeDir("outputs"); err != nil {
		return nil, "", err
	}

	effectiveEntrypoint := plan.entrypoint
	if len(plan.packageZip) > 0 {
		zr, err := zip.NewReader(bytes.NewReader(plan.packageZip), int64(len(plan.packageZip)))
		if err != nil {
			return nil, "", fmt.Errorf("%w: invalid zip archive", ErrInvalidRequest)
		}
		if len(zr.File) > maxZipRawEntries {
			return nil, "", fmt.Errorf("%w: zip archive entry count exceeds limit", ErrInvalidRequest)
		}
		var fileCount int
		var totalUncompressed int64
		for _, f := range zr.File {
			if f.Mode()&os.ModeSymlink != 0 {
				return nil, "", fmt.Errorf("%w: symlinks prohibited in zip archive", ErrInvalidRequest)
			}
			if f.FileInfo().IsDir() {
				continue
			}
			fileCount++
			if fileCount > maxZipEntryCount {
				return nil, "", fmt.Errorf("%w: zip file count exceeds limit", ErrInvalidRequest)
			}
			cleanPath, err := validateRelativePath(f.Name)
			if err != nil {
				return nil, "", fmt.Errorf("%w: unsafe zip entry path %q", ErrInvalidRequest, f.Name)
			}
			rc, err := f.Open()
			if err != nil {
				return nil, "", fmt.Errorf("%w: failed to read zip entry %q", ErrInvalidRequest, f.Name)
			}
			data, readErr := io.ReadAll(io.LimitReader(rc, maxZipSingleFileBytes+1))
			rc.Close()
			if readErr != nil {
				return nil, "", fmt.Errorf("%w: failed to read zip entry %q", ErrInvalidRequest, f.Name)
			}
			if len(data) > maxZipSingleFileBytes {
				return nil, "", fmt.Errorf("%w: zip entry %q too large", ErrInvalidRequest, cleanPath)
			}
			totalUncompressed += int64(len(data))
			if totalUncompressed > maxZipUncompressedBytes {
				return nil, "", fmt.Errorf("%w: zip uncompressed size exceeds limit", ErrInvalidRequest)
			}
			if isIgnoredZipMetadata(cleanPath) || isReservedZipPath(cleanPath) {
				continue
			}
			mode := int64(0444)
			if strings.HasPrefix(cleanPath, "scripts/") {
				mode = 0555
			}
			if err := writeFile(cleanPath, mode, data); err != nil {
				return nil, "", err
			}
		}
	} else {
		inlinePath := inlineScriptPath(plan.runtime)
		if err := writeDir("_inline"); err != nil {
			return nil, "", err
		}
		if err := writeFile(inlinePath, 0555, []byte(plan.inlineScript)); err != nil {
			return nil, "", err
		}
		effectiveEntrypoint = inlinePath
	}

	for _, f := range plan.inputFiles {
		if err := writeFile("inputs/"+f.filename, 0444, f.content); err != nil {
			return nil, "", err
		}
	}
	if err := writeFile("params.json", 0444, []byte(plan.parametersJSON)); err != nil {
		return nil, "", err
	}
	if err := tw.Close(); err != nil {
		return nil, "", err
	}
	return buf.Bytes(), effectiveEntrypoint, nil
}

func extractArtifactsFromTar(r io.Reader, maxFiles int, maxSingleBytes, maxTotalBytes int64) ([]ArtifactFile, bool, []string, error) {
	tr := tar.NewReader(r)
	artifacts := make([]ArtifactFile, 0)
	artifactDeduper := newFilenameDeduper(maxFiles)
	var totalBytes int64
	var warnings []string
	truncated, warnedNonRegular := false, false

	for {
		hdr, err := tr.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			return artifacts, truncated, warnings, err
		}
		if strings.TrimPrefix(hdr.Name, "./") == ".athena_artifacts_truncated" {
			truncated = true
			continue
		}
		if hdr.Typeflag == tar.TypeDir {
			continue
		}
		// Strictly skip symlinks, hardlinks, device nodes, FIFOs, etc.
		if hdr.Typeflag != tar.TypeReg && hdr.Typeflag != tar.TypeRegA {
			if !warnedNonRegular {
				warnings = append(warnings, "skipped_non_regular_artifact")
				warnedNonRegular = true
			}
			continue
		}

		relName, ok := normalizeArtifactTarName(hdr.Name)
		if !ok {
			continue
		}
		flatName, err := sanitizeFlatFilename(strings.ReplaceAll(relName, "/", "_"))
		if err != nil {
			continue
		}
		if len(artifacts) >= maxFiles {
			truncated = true
			break
		}
		if hdr.Size > maxSingleBytes || totalBytes+hdr.Size > maxTotalBytes {
			truncated = true
			continue
		}

		data, err := io.ReadAll(io.LimitReader(tr, maxSingleBytes+1))
		if err != nil {
			return artifacts, truncated, warnings, err
		}
		if int64(len(data)) > maxSingleBytes || totalBytes+int64(len(data)) > maxTotalBytes {
			truncated = true
			continue
		}

		totalBytes += int64(len(data))
		artifacts = append(artifacts, ArtifactFile{
			Filename:      artifactDeduper.dedupe(flatName),
			ContentBase64: base64.StdEncoding.EncodeToString(data),
			SizeBytes:     int64(len(data)),
		})
	}

	return artifacts, truncated, warnings, nil
}

func normalizeArtifactTarName(raw string) (string, bool) {
	trimmed := strings.TrimPrefix(strings.TrimPrefix(raw, "./"), "/")
	if trimmed == "outputs" || trimmed == "outputs/" {
		return "", false
	}
	clean, err := validateRelativePath(strings.TrimPrefix(trimmed, "outputs/"))
	return clean, err == nil
}

func validateRelativePath(raw string) (string, error) {
	if raw == "" || len(raw) > 240 {
		return "", errors.New("empty_or_too_long")
	}
	if strings.HasPrefix(raw, "/") || strings.ContainsAny(raw, "\\:") || strings.IndexFunc(raw, unicode.IsControl) >= 0 {
		return "", errors.New("unsafe_path")
	}
	for _, seg := range strings.Split(raw, "/") {
		if seg == "" || seg == "." || seg == ".." {
			return "", errors.New("invalid_segment")
		}
	}
	return raw, nil
}

func sanitizeFlatFilename(raw string) (string, error) {
	base := strings.TrimSpace(path.Base(strings.ReplaceAll(raw, "\\", "/")))
	if base == "" || base == "." || base == ".." || len(base) > 255 {
		return "", errors.New("invalid_filename")
	}
	if strings.ContainsAny(base, "/:") || strings.IndexFunc(base, unicode.IsControl) >= 0 {
		return "", errors.New("invalid_filename_chars")
	}
	return base, nil
}

type filenameDeduper struct {
	allocated  map[string]struct{}
	nextSuffix map[string]int
}

func newFilenameDeduper(capHint int) *filenameDeduper {
	capHint = max(capHint, 4)
	return &filenameDeduper{
		allocated:  make(map[string]struct{}, capHint),
		nextSuffix: make(map[string]int, capHint),
	}
}

func (d *filenameDeduper) dedupe(name string) string {
	lower := strings.ToLower(name)
	if _, exists := d.allocated[lower]; !exists {
		d.allocated[lower] = struct{}{}
		return name
	}
	ext := path.Ext(name)
	stem := strings.TrimSuffix(name, ext)
	if stem == "" {
		stem, ext = name, ""
	}
	idx := max(d.nextSuffix[lower], 2)
	for {
		cand := fmt.Sprintf("%s_%d%s", stem, idx, ext)
		idx++
		candLower := strings.ToLower(cand)
		if _, exists := d.allocated[candLower]; !exists {
			d.nextSuffix[lower] = idx
			d.allocated[candLower] = struct{}{}
			return cand
		}
	}
}

func isIgnoredZipMetadata(cleanPath string) bool {
	segments := strings.Split(cleanPath, "/")
	if len(segments) == 0 || segments[0] == "__MACOSX" {
		return true
	}
	if len(segments) == 1 {
		lower := strings.ToLower(segments[0])
		if lower == "thumbs.db" || lower == "desktop.ini" {
			return true
		}
	}
	for _, seg := range segments {
		if seg == ".DS_Store" || strings.HasPrefix(seg, "._") {
			return true
		}
	}
	return false
}

func isReservedZipPath(cleanPath string) bool {
	if cleanPath == "params.json" {
		return true
	}
	first, _, _ := strings.Cut(cleanPath, "/")
	return first == "outputs" || first == "inputs" || first == "_inline"
}

func inlineScriptPath(runtime string) string {
	switch runtime {
	case "python":
		return "_inline/script.py"
	case "node":
		return "_inline/script.js"
	default:
		return "_inline/script.sh"
	}
}

func isSafeIdentifier(s string) bool {
	if len(s) == 0 || len(s) > 96 {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		if !((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
			return false
		}
	}
	return true
}

func buildContainerName(execID string) string {
	if len(execID) > 40 {
		execID = execID[:40]
	}
	return fmt.Sprintf("athena-exec-%s-%s", execID, randomHex(4))
}

func randomHex(nBytes int) string {
	buf := make([]byte, nBytes)
	if _, err := rand.Read(buf); err != nil {
		return strconv.FormatInt(time.Now().UnixNano(), 16)
	}
	return hex.EncodeToString(buf)
}
