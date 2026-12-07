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
	"time"
	"unicode"
)

var (
	ErrInvalidRequest = errors.New("sandbox_request_invalid")
	ErrBusy           = errors.New("sandbox_busy")
)

const (
	maxInlineScriptBytes    = 64 * 1024
	maxZipUncompressedBytes = 100 * 1024 * 1024
	maxZipEntryCount        = 500
	maxZipRawEntries        = 4096
	maxZipSingleFileBytes   = 25 * 1024 * 1024
	maxInputTotalBytes      = 50 * 1024 * 1024
	maxEnvParamsBytes       = 64 * 1024
	defaultConcurrencyWait  = 5 * time.Second
)

type InputFile struct {
	Filename      string `json:"filename"`
	ContentBase64 string `json:"content_base64"`
}

type ExecuteRequest struct {
	ExecutionID      string      `json:"execution_id"`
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
	Output             string         `json:"output"`
	Truncated          bool           `json:"truncated"`
	Artifacts          []ArtifactFile `json:"artifacts"`
	ArtifactsTruncated bool           `json:"artifacts_truncated,omitempty"`
	Warnings           []string       `json:"warnings,omitempty"`
}

type SandboxExecutor struct {
	cfg    Config
	docker DockerClient
	sem    chan struct{}
}

func NewSandboxExecutor(cfg Config, docker DockerClient) *SandboxExecutor {
	return &SandboxExecutor{
		cfg:    cfg,
		docker: docker,
		sem:    make(chan struct{}, cfg.MaxConcurrency),
	}
}

func (e *SandboxExecutor) Execute(ctx context.Context, req ExecuteRequest) (ExecuteResponse, error) {
	norm, err := e.validateAndNormalize(req)
	if err != nil {
		return ExecuteResponse{}, err
	}

	tarBytes, effectiveEntrypoint, err := buildWorkspaceTar(norm)
	if err != nil {
		return ExecuteResponse{}, err
	}

	// Acquire bounded concurrency slot
	acquireTimer := time.NewTimer(defaultConcurrencyWait)
	select {
	case e.sem <- struct{}{}:
		acquireTimer.Stop()
		defer func() { <-e.sem }()
	case <-acquireTimer.C:
		return ExecuteResponse{}, ErrBusy
	case <-ctx.Done():
		acquireTimer.Stop()
		return ExecuteResponse{}, ctx.Err()
	}

	containerName := buildContainerName(norm.executionID)
	spec := e.buildContainerSpec(norm, effectiveEntrypoint)

	createCtx, cancelCreate := context.WithTimeout(ctx, 15*time.Second)
	containerID, err := e.docker.CreateContainer(createCtx, containerName, spec)
	cancelCreate()
	if err != nil {
		return ExecuteResponse{}, err
	}
	defer func() {
		rmCtx, cancelRm := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancelRm()
		if rmErr := e.docker.RemoveContainer(rmCtx, containerID); rmErr != nil {
			log.Printf("sandbox_gc_remove_failed container_id=%s err=%v", containerID, rmErr)
		}
	}()

	putCtx, cancelPut := context.WithTimeout(ctx, 30*time.Second)
	err = e.docker.PutArchive(putCtx, containerID, "/sandbox-in", bytes.NewReader(tarBytes))
	cancelPut()
	if err != nil {
		return ExecuteResponse{}, err
	}

	attachCtx, cancelAttach := context.WithCancel(context.Background())
	defer cancelAttach()
	attachStream, attachErr := e.docker.AttachContainer(attachCtx, containerID)
	if attachErr != nil {
		return ExecuteResponse{}, attachErr
	}
	defer attachStream.Close()

	type attachResult struct {
		logs           string
		logTruncated   bool
		stdoutTar      []byte
		stdoutOverflow bool
		err            error
	}
	attachDone := make(chan attachResult, 1)
	maxStdoutTarBytes := e.cfg.MaxArtifactsTotalByte + 2*1024*1024
	go func() {
		logs, logTrunc, stdoutTar, stdoutOver, streamErr := demuxAttachStream(
			attachStream,
			e.cfg.MaxOutputBytes,
			maxStdoutTarBytes,
		)
		attachDone <- attachResult{
			logs:           logs,
			logTruncated:   logTrunc,
			stdoutTar:      stdoutTar,
			stdoutOverflow: stdoutOver,
			err:            streamErr,
		}
	}()

	startCtx, cancelStart := context.WithTimeout(ctx, 15*time.Second)
	err = e.docker.StartContainer(startCtx, containerID)
	cancelStart()
	if err != nil {
		cancelAttach()
		_ = attachStream.Close()
		<-attachDone
		return ExecuteResponse{}, err
	}

	waitCtx, cancelWait := context.WithTimeout(ctx, norm.timeout)
	statusCode, waitErr := e.docker.WaitContainer(waitCtx, containerID)
	cancelWait()

	timedOut := false
	if waitErr != nil {
		if errors.Is(waitErr, context.DeadlineExceeded) && ctx.Err() == nil {
			timedOut = true
			statusCode = -1
			killCtx, cancelKill := context.WithTimeout(context.Background(), 5*time.Second)
			if killErr := e.docker.KillContainer(killCtx, containerID); killErr != nil {
				log.Printf("sandbox_kill_failed container_id=%s err=%v", containerID, killErr)
			}
			cancelKill()
		} else {
			cancelAttach()
			_ = attachStream.Close()
			<-attachDone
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

	output := attached.logs
	logTruncated := attached.logTruncated
	if output == "" && attached.err != nil {
		logCtx, cancelLog := context.WithTimeout(context.Background(), 10*time.Second)
		fallbackOut, fallbackTrunc, logErr := e.docker.GetLogs(logCtx, containerID, e.cfg.MaxOutputBytes)
		cancelLog()
		if logErr != nil {
			log.Printf("sandbox_logs_failed execution_id=%s container_id=%s err=%v", norm.executionID, containerID, logErr)
		} else {
			output = fallbackOut
			logTruncated = fallbackTrunc
		}
	}

	var artifacts []ArtifactFile
	var artifactsTruncated bool
	var warnings []string

	if !timedOut && len(attached.stdoutTar) > 0 {
		var parseWarnings []string
		var artErr error
		artifacts, artifactsTruncated, parseWarnings, artErr = extractArtifactsFromTar(
			bytes.NewReader(attached.stdoutTar),
			e.cfg.MaxArtifactFiles,
			e.cfg.MaxArtifactFileBytes,
			e.cfg.MaxArtifactsTotalByte,
		)
		if artErr != nil {
			log.Printf("sandbox_artifacts_parse_failed execution_id=%s err=%v", norm.executionID, artErr)
			warnings = append(warnings, "artifacts_parse_failed")
		}
		if attached.stdoutOverflow {
			artifactsTruncated = true
		}
		warnings = append(warnings, parseWarnings...)
	}

	if artifacts == nil {
		artifacts = []ArtifactFile{}
	}

	return ExecuteResponse{
		ExecutionID:        norm.executionID,
		ExitCode:           statusCode,
		TimedOut:           timedOut,
		Output:             output,
		Truncated:          logTruncated,
		Artifacts:          artifacts,
		ArtifactsTruncated: artifactsTruncated,
		Warnings:           warnings,
	}, nil
}

func (e *SandboxExecutor) SweepOrphans(ctx context.Context) int {
	listCtx, cancelList := context.WithTimeout(ctx, 10*time.Second)
	containers, err := e.docker.ListSandboxContainers(listCtx)
	cancelList()
	if err != nil {
		log.Printf("sandbox_gc_list_failed err=%v", err)
		return 0
	}

	maxAge := int64(e.cfg.MaxTimeout.Seconds()) + 120
	cutoff := time.Now().Unix() - maxAge
	removed := 0
	for _, c := range containers {
		createdAt := c.Created
		if raw, ok := c.Labels["athena.created_at"]; ok {
			if parsed, parseErr := strconv.ParseInt(raw, 10, 64); parseErr == nil && parsed > 0 {
				createdAt = parsed
			}
		}
		if createdAt > 0 && createdAt < cutoff {
			rmCtx, cancelRm := context.WithTimeout(ctx, 10*time.Second)
			if rmErr := e.docker.RemoveContainer(rmCtx, c.ID); rmErr == nil {
				removed++
			} else {
				log.Printf("sandbox_gc_orphan_remove_failed container_id=%s err=%v", c.ID, rmErr)
			}
			cancelRm()
		}
	}
	return removed
}

type normalizedRequest struct {
	executionID    string
	runtime        string
	entrypoint     string
	packageZip     []byte
	inlineScript   string
	parametersJSON string
	timeout        time.Duration
	inputFiles     []decodedInputFile
}

type decodedInputFile struct {
	filename string
	content  []byte
}

func (e *SandboxExecutor) validateAndNormalize(req ExecuteRequest) (normalizedRequest, error) {
	execID := strings.TrimSpace(req.ExecutionID)
	if execID == "" {
		execID = "sbxexec_" + randomHex(8)
	}
	if !isSafeIdentifier(execID) {
		return normalizedRequest{}, fmt.Errorf("%w: invalid execution_id", ErrInvalidRequest)
	}

	rt := strings.ToLower(strings.TrimSpace(req.Runtime))
	if rt == "" {
		rt = "auto"
	}
	switch rt {
	case "python", "bash", "sh", "node", "auto":
	default:
		return normalizedRequest{}, fmt.Errorf("%w: unsupported runtime %q", ErrInvalidRequest, rt)
	}

	hasPackage := strings.TrimSpace(req.PackageZipBase64) != ""
	hasInline := req.InlineScript != ""
	if hasPackage == hasInline {
		return normalizedRequest{}, fmt.Errorf("%w: specify exactly one of package_zip_base64 or inline_script", ErrInvalidRequest)
	}

	var packageBytes []byte
	entrypoint := ""
	if hasPackage {
		rawEntrypoint := strings.TrimSpace(req.Entrypoint)
		cleanEntrypoint, err := validateRelativePath(rawEntrypoint)
		if err != nil {
			return normalizedRequest{}, fmt.Errorf("%w: invalid entrypoint", ErrInvalidRequest)
		}
		decoded, err := base64.StdEncoding.DecodeString(strings.TrimSpace(req.PackageZipBase64))
		if err != nil || len(decoded) == 0 {
			return normalizedRequest{}, fmt.Errorf("%w: invalid package_zip_base64", ErrInvalidRequest)
		}
		packageBytes = decoded
		entrypoint = cleanEntrypoint
	} else {
		if len(req.InlineScript) > maxInlineScriptBytes {
			return normalizedRequest{}, fmt.Errorf("%w: inline_script exceeds %d bytes", ErrInvalidRequest, maxInlineScriptBytes)
		}
	}

	paramsJSON := strings.TrimSpace(req.ParametersJSON)
	if paramsJSON == "" {
		paramsJSON = "{}"
	} else if !json.Valid([]byte(paramsJSON)) {
		return normalizedRequest{}, fmt.Errorf("%w: parameters_json must be valid JSON", ErrInvalidRequest)
	}

	timeout := e.cfg.DefaultTimeout
	if req.TimeoutSeconds > 0 {
		timeout = time.Duration(req.TimeoutSeconds) * time.Second
		if timeout > e.cfg.MaxTimeout {
			timeout = e.cfg.MaxTimeout
		}
	}

	decodedInputs := make([]decodedInputFile, 0, len(req.InputFiles))
	inputDeduper := newFilenameDeduper(len(req.InputFiles))
	var totalInputBytes int64
	for _, f := range req.InputFiles {
		safeName, err := sanitizeFlatFilename(f.Filename)
		if err != nil {
			return normalizedRequest{}, fmt.Errorf("%w: invalid input filename %q", ErrInvalidRequest, f.Filename)
		}
		safeName = inputDeduper.dedupe(safeName)
		content, err := base64.StdEncoding.DecodeString(strings.TrimSpace(f.ContentBase64))
		if err != nil {
			return normalizedRequest{}, fmt.Errorf("%w: invalid base64 for input file %q", ErrInvalidRequest, f.Filename)
		}
		totalInputBytes += int64(len(content))
		if totalInputBytes > maxInputTotalBytes {
			return normalizedRequest{}, fmt.Errorf("%w: input files exceed limit", ErrInvalidRequest)
		}
		decodedInputs = append(decodedInputs, decodedInputFile{
			filename: safeName,
			content:  content,
		})
	}

	return normalizedRequest{
		executionID:    execID,
		runtime:        rt,
		entrypoint:     entrypoint,
		packageZip:     packageBytes,
		inlineScript:   req.InlineScript,
		parametersJSON: paramsJSON,
		timeout:        timeout,
		inputFiles:     decodedInputs,
	}, nil
}

func (e *SandboxExecutor) buildContainerSpec(norm normalizedRequest, effectiveEntrypoint string) ContainerCreateRequest {
	envParams := norm.parametersJSON
	if len(envParams) > maxEnvParamsBytes {
		envParams = "{}"
	}

	envVars := []string{
		"ATHENA_SANDBOX_RUNTIME=" + norm.runtime,
		"ATHENA_SANDBOX_ENTRYPOINT=" + effectiveEntrypoint,
		"ATHENA_SKILL_WORK_DIR=/workspace",
		"ATHENA_SANDBOX_PARAMS_FILE=/workspace/params.json",
		"ATHENA_SANDBOX_INPUT_DIR=/workspace/inputs",
		"ATHENA_SANDBOX_OUTPUT_DIR=/workspace/outputs",
		"ATHENA_SANDBOX_MAX_ARTIFACT_FILES=" + strconv.Itoa(e.cfg.MaxArtifactFiles),
		"ATHENA_SANDBOX_MAX_ARTIFACT_FILE_BYTES=" + strconv.FormatInt(e.cfg.MaxArtifactFileBytes, 10),
		"ATHENA_SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES=" + strconv.FormatInt(e.cfg.MaxArtifactsTotalByte, 10),
		"ATHENA_SKILL_PARAMETERS=" + envParams,
	}

	memoryBytes := e.cfg.MemoryMB * 1024 * 1024
	nanoCpus := int64(e.cfg.CPUs * 1e9)
	fsizeBytes := e.cfg.FSizeMB * 1024 * 1024
	workspaceMB := e.cfg.WorkspaceMB
	if workspaceMB <= 0 {
		workspaceMB = 256
	}

	hostCfg := HostConfig{
		NetworkMode:    "none",
		ReadonlyRootfs: true,
		Privileged:     false,
		CapDrop:        []string{"ALL"},
		SecurityOpt:    []string{"no-new-privileges:true"},
		Tmpfs: map[string]string{
			"/workspace": fmt.Sprintf("rw,exec,nosuid,nodev,size=%dm,uid=1000,gid=1000,mode=0755", workspaceMB),
			"/tmp":       fmt.Sprintf("rw,nosuid,nodev,size=%dm,uid=1000,gid=1000,mode=1777", e.cfg.TmpfsMB),
		},
		Memory:     memoryBytes,
		MemorySwap: memoryBytes,
		NanoCpus:   nanoCpus,
		PidsLimit:  e.cfg.PidsLimit,
		Ulimits: []Ulimit{
			{Name: "fsize", Soft: fsizeBytes, Hard: fsizeBytes},
			{Name: "nofile", Soft: e.cfg.NoFile, Hard: e.cfg.NoFile},
		},
		Runtime: e.cfg.OCIRuntime,
	}

	return ContainerCreateRequest{
		Image:           e.cfg.RuntimeImage,
		User:            "1000:1000",
		WorkingDir:      "/workspace",
		Tty:             false,
		OpenStdin:       false,
		NetworkDisabled: true,
		Env:             envVars,
		Labels: map[string]string{
			"athena.sandbox":         "true",
			"athena.sandbox.managed": "true",
			"athena.execution_id":    norm.executionID,
			"athena.created_at":      strconv.FormatInt(time.Now().Unix(), 10),
		},
		Volumes: map[string]struct{}{
			"/sandbox-in": {},
		},
		HostConfig: hostCfg,
	}
}

func buildWorkspaceTar(norm normalizedRequest) ([]byte, string, error) {
	var buf bytes.Buffer
	tw := tar.NewWriter(&buf)
	now := time.Now()

	writeDir := func(name string) error {
		return tw.WriteHeader(&tar.Header{
			Typeflag: tar.TypeDir,
			Name:     strings.TrimSuffix(name, "/") + "/",
			Mode:     0555,
			Uid:      0,
			Gid:      0,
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
			Uid:      0,
			Gid:      0,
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

	effectiveEntrypoint := norm.entrypoint
	if len(norm.packageZip) > 0 {
		zr, err := zip.NewReader(bytes.NewReader(norm.packageZip), int64(len(norm.packageZip)))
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
		inlinePath := inlineScriptPath(norm.runtime)
		if err := writeDir("_inline"); err != nil {
			return nil, "", err
		}
		if err := writeFile(inlinePath, 0555, []byte(norm.inlineScript)); err != nil {
			return nil, "", err
		}
		effectiveEntrypoint = inlinePath
	}

	for _, f := range norm.inputFiles {
		if err := writeFile("inputs/"+f.filename, 0444, f.content); err != nil {
			return nil, "", err
		}
	}

	if err := writeFile("params.json", 0444, []byte(norm.parametersJSON)); err != nil {
		return nil, "", err
	}

	if err := tw.Close(); err != nil {
		return nil, "", err
	}
	return buf.Bytes(), effectiveEntrypoint, nil
}

func extractArtifactsFromTar(
	r io.Reader,
	maxFiles int,
	maxSingleBytes int64,
	maxTotalBytes int64,
) ([]ArtifactFile, bool, []string, error) {
	tr := tar.NewReader(r)
	artifacts := make([]ArtifactFile, 0)
	artifactDeduper := newFilenameDeduper(maxFiles)
	var totalBytes int64
	truncated := false
	var warnings []string
	warnedNonRegular := false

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
		if hdr.Size > maxSingleBytes {
			truncated = true
			continue
		}
		if totalBytes+hdr.Size > maxTotalBytes {
			truncated = true
			continue
		}

		data, err := io.ReadAll(io.LimitReader(tr, maxSingleBytes+1))
		if err != nil {
			return artifacts, truncated, warnings, err
		}
		if int64(len(data)) > maxSingleBytes {
			truncated = true
			continue
		}
		if totalBytes+int64(len(data)) > maxTotalBytes {
			truncated = true
			continue
		}

		uniqueName := artifactDeduper.dedupe(flatName)
		totalBytes += int64(len(data))
		artifacts = append(artifacts, ArtifactFile{
			Filename:      uniqueName,
			ContentBase64: base64.StdEncoding.EncodeToString(data),
			SizeBytes:     int64(len(data)),
		})
	}

	return artifacts, truncated, warnings, nil
}

func normalizeArtifactTarName(raw string) (string, bool) {
	trimmed := strings.TrimPrefix(raw, "./")
	trimmed = strings.TrimPrefix(trimmed, "/")
	if trimmed == "outputs" || trimmed == "outputs/" {
		return "", false
	}
	trimmed = strings.TrimPrefix(trimmed, "outputs/")
	clean, err := validateRelativePath(trimmed)
	if err != nil {
		return "", false
	}
	return clean, true
}

func validateRelativePath(raw string) (string, error) {
	if raw == "" || len(raw) > 240 {
		return "", errors.New("empty_or_too_long")
	}
	if strings.HasPrefix(raw, "/") || strings.Contains(raw, "\\") || strings.Contains(raw, ":") {
		return "", errors.New("unsafe_path_prefix")
	}
	for _, r := range raw {
		if unicode.IsControl(r) {
			return "", errors.New("control_char")
		}
	}
	segments := strings.Split(raw, "/")
	for _, seg := range segments {
		if seg == "" || seg == "." || seg == ".." {
			return "", errors.New("invalid_segment")
		}
	}
	return raw, nil
}

func sanitizeFlatFilename(raw string) (string, error) {
	replaced := strings.ReplaceAll(raw, "\\", "/")
	base := path.Base(replaced)
	base = strings.TrimSpace(base)
	if base == "" || base == "." || base == ".." || len(base) > 255 {
		return "", errors.New("invalid_filename")
	}
	if strings.Contains(base, "/") || strings.Contains(base, ":") {
		return "", errors.New("invalid_filename_chars")
	}
	for _, r := range base {
		if unicode.IsControl(r) {
			return "", errors.New("control_char")
		}
	}
	return base, nil
}

type filenameDeduper struct {
	allocated  map[string]struct{}
	nextSuffix map[string]int
}

func newFilenameDeduper(capHint int) *filenameDeduper {
	if capHint < 4 {
		capHint = 4
	}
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
		stem = name
		ext = ""
	}
	idx := d.nextSuffix[lower]
	if idx < 2 {
		idx = 2
	}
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
	if len(segments) == 0 {
		return true
	}
	if segments[0] == "__MACOSX" {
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
	segments := strings.Split(cleanPath, "/")
	if len(segments) == 0 {
		return true
	}
	switch segments[0] {
	case "outputs", "inputs", "_inline":
		return true
	}
	return cleanPath == "params.json"
}

func inlineScriptPath(runtime string) string {
	switch runtime {
	case "python":
		return "_inline/script.py"
	case "node":
		return "_inline/script.js"
	case "bash", "sh", "auto":
		return "_inline/script.sh"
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
		valid := (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-'
		if !valid {
			return false
		}
	}
	return true
}

func buildContainerName(execID string) string {
	shortID := execID
	if len(shortID) > 40 {
		shortID = shortID[:40]
	}
	return fmt.Sprintf("athena-exec-%s-%s", shortID, randomHex(4))
}

func randomHex(nBytes int) string {
	buf := make([]byte, nBytes)
	if _, err := rand.Read(buf); err != nil {
		return strconv.FormatInt(time.Now().UnixNano(), 16)
	}
	return hex.EncodeToString(buf)
}
