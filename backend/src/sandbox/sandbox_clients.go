package sandbox

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"

	"athena-golang/src/config"
	skillrt "athena-golang/src/skill/runtime"
	"athena-golang/src/web"
)

const maxLogOutputBytes = 128 * 1024

// DelegatingSandboxExecutionClient 对应 DelegatingSandboxExecutionClient.java，按 mode 分派至远程网关或本地子进程。
type DelegatingSandboxExecutionClient struct {
	props  *config.AthenaProperties
	local  *LocalProcessSandboxClient
	remote *RemoteHTTPSandboxClient
}

func NewDelegatingSandboxExecutionClient(props *config.AthenaProperties) *DelegatingSandboxExecutionClient {
	return &DelegatingSandboxExecutionClient{
		props:  props,
		local:  NewLocalProcessSandboxClient(props),
		remote: NewRemoteHTTPSandboxClient(props),
	}
}

func (c *DelegatingSandboxExecutionClient) IsRemote() bool {
	if c.props == nil {
		return false
	}
	return strings.EqualFold(strings.TrimSpace(c.props.Sandbox.Mode), "remote")
}

func (c *DelegatingSandboxExecutionClient) IsIsolatedRuntimeAvailable() bool {
	if !c.IsRemote() || c.props == nil {
		return false
	}
	return strings.TrimSpace(c.props.Sandbox.Endpoint) != "" &&
		strings.TrimSpace(c.props.Sandbox.AuthToken) != ""
}

func (c *DelegatingSandboxExecutionClient) Execute(req *SandboxExecutionRequest) (*SandboxExecutionResult, error) {
	if c.IsRemote() {
		return c.remote.Execute(req)
	}
	return c.local.Execute(req)
}

// LocalProcessSandboxClient 本地子进程沙盒执行器（仅用于本地开发与单元测试）。
type LocalProcessSandboxClient struct {
	props *config.AthenaProperties
}

func NewLocalProcessSandboxClient(props *config.AthenaProperties) *LocalProcessSandboxClient {
	return &LocalProcessSandboxClient{props: props}
}

func (c *LocalProcessSandboxClient) IsRemote() bool                   { return false }
func (c *LocalProcessSandboxClient) IsIsolatedRuntimeAvailable() bool { return false }

func (c *LocalProcessSandboxClient) Execute(req *SandboxExecutionRequest) (*SandboxExecutionResult, error) {
	if req == nil {
		return nil, web.ErrUnprocessable("sandbox_request_invalid")
	}
	rt, err := NormalizeRuntime(req.Runtime)
	if err != nil {
		return nil, err
	}
	hasPkg := len(req.PackageZipBytes) > 0
	hasInline := req.InlineScript != ""
	if hasPkg == hasInline {
		return nil, web.ErrUnprocessable("sandbox_request_invalid")
	}

	timeout := req.Timeout
	if timeout <= 0 {
		timeout = 60 * time.Second
		if c.props != nil && c.props.Sandbox.TimeoutSeconds > 0 {
			timeout = time.Duration(c.props.Sandbox.TimeoutSeconds) * time.Second
		}
	}

	workDir, err := os.MkdirTemp("", "athena-sandbox-*")
	if err != nil {
		return nil, web.ErrServiceUnavailable("sandbox_work_dir_failed")
	}
	defer os.RemoveAll(workDir)

	inputsDir := filepath.Join(workDir, "inputs")
	outputsDir := filepath.Join(workDir, "outputs")
	_ = os.MkdirAll(inputsDir, 0o700)
	_ = os.MkdirAll(outputsDir, 0o700)

	var entrypoint string
	if hasPkg {
		ep, err := skillrt.ValidateMemberPath(req.Entrypoint, false)
		if err != nil {
			return nil, err
		}
		entrypoint = ep
		if err := extractZipToDir(req.PackageZipBytes, workDir); err != nil {
			return nil, err
		}
	} else {
		entrypoint = InlineScriptFilename(rt)
		if err := os.WriteFile(filepath.Join(workDir, entrypoint), []byte(req.InlineScript), 0o600); err != nil {
			return nil, web.ErrServiceUnavailable("sandbox_write_failed")
		}
	}

	for _, in := range req.InputFiles {
		name := filepath.Base(strings.ReplaceAll(in.Filename, `\`, "/"))
		if name == "" || name == "." || name == ".." {
			continue
		}
		_ = os.WriteFile(filepath.Join(inputsDir, name), in.Content, 0o600)
	}

	paramsJSON, _ := json.Marshal(req.Parameters)
	_ = os.WriteFile(filepath.Join(workDir, "parameters.json"), paramsJSON, 0o600)

	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()

	var cmd *exec.Cmd
	switch rt {
	case "bash":
		cmd = exec.CommandContext(ctx, "bash", entrypoint)
	case "node":
		cmd = exec.CommandContext(ctx, "node", entrypoint)
	default:
		py := "python3"
		if c.props != nil && strings.TrimSpace(c.props.Skill.PythonExecutable) != "" {
			py = strings.TrimSpace(c.props.Skill.PythonExecutable)
		}
		cmd = exec.CommandContext(ctx, py, entrypoint)
	}
	paramsFilePath := filepath.Join(workDir, "parameters.json")
	cmd.Dir = workDir
	cmd.Env = []string{
		"PATH=" + os.Getenv("PATH"),
		"ATHENA_INPUTS_DIR=" + inputsDir,
		"ATHENA_OUTPUTS_DIR=" + outputsDir,
		"ATHENA_PARAMETERS_FILE=" + paramsFilePath,
		"ATHENA_SANDBOX_INPUT_DIR=" + inputsDir,
		"ATHENA_SANDBOX_OUTPUT_DIR=" + outputsDir,
		"ATHENA_SANDBOX_PARAMS_FILE=" + paramsFilePath,
		"ATHENA_SKILL_WORK_DIR=" + workDir,
		"ATHENA_SKILL_PARAMETERS=" + string(paramsJSON),
	}
	var stdoutBuf, stderrBuf bytes.Buffer
	cmd.Stdout = &limitedBuffer{buf: &stdoutBuf, max: maxLogOutputBytes}
	cmd.Stderr = &limitedBuffer{buf: &stderrBuf, max: maxLogOutputBytes}

	runErr := cmd.Run()
	exitCode := 0
	timedOut := ctx.Err() == context.DeadlineExceeded
	if runErr != nil {
		if ee, ok := runErr.(*exec.ExitError); ok {
			exitCode = ee.ExitCode()
		} else {
			exitCode = -1
		}
	}

	var artifacts []SandboxArtifactFile
	entries, _ := os.ReadDir(outputsDir)
	maxArts := req.MaxArtifacts
	if maxArts <= 0 {
		maxArts = 10
	}
	var totalBytes int64
	maxTotal := req.MaxArtifactsTotalBytes
	if maxTotal <= 0 {
		maxTotal = 50 * 1024 * 1024
	}
	for _, entry := range entries {
		if entry.IsDir() || len(artifacts) >= maxArts {
			continue
		}
		data, err := os.ReadFile(filepath.Join(outputsDir, entry.Name()))
		if err != nil {
			continue
		}
		if totalBytes+int64(len(data)) > maxTotal {
			break
		}
		totalBytes += int64(len(data))
		artifacts = append(artifacts, SandboxArtifactFile{Filename: entry.Name(), Content: data})
	}

	return &SandboxExecutionResult{
		ExitCode:  exitCode,
		Stdout:    stdoutBuf.String(),
		Stderr:    stderrBuf.String(),
		TimedOut:  timedOut,
		Artifacts: artifacts,
	}, nil
}

// RemoteHTTPSandboxClient 远程 Docker 沙盒编排网关 HTTP 客户端。
type RemoteHTTPSandboxClient struct {
	props      *config.AthenaProperties
	httpClient *http.Client
}

func NewRemoteHTTPSandboxClient(props *config.AthenaProperties) *RemoteHTTPSandboxClient {
	hc := config.NewStreamingHTTPClient()
	hc.CheckRedirect = func(*http.Request, []*http.Request) error {
		return http.ErrUseLastResponse
	}
	return &RemoteHTTPSandboxClient{props: props, httpClient: hc}
}

func (c *RemoteHTTPSandboxClient) IsRemote() bool { return true }
func (c *RemoteHTTPSandboxClient) IsIsolatedRuntimeAvailable() bool {
	return c.props != nil && strings.TrimSpace(c.props.Sandbox.Endpoint) != "" && strings.TrimSpace(c.props.Sandbox.AuthToken) != ""
}

func (c *RemoteHTTPSandboxClient) Execute(req *SandboxExecutionRequest) (*SandboxExecutionResult, error) {
	if !c.IsIsolatedRuntimeAvailable() {
		return nil, web.ErrServiceUnavailable("sandbox_unavailable")
	}
	timeout := req.Timeout
	if timeout <= 0 {
		timeout = 60 * time.Second
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout+15*time.Second)
	defer cancel()

	inputs := make([]map[string]any, 0, len(req.InputFiles))
	for _, f := range req.InputFiles {
		inputs = append(inputs, map[string]any{
			"filename":       f.Filename,
			"content_base64": base64.StdEncoding.EncodeToString(f.Content),
		})
	}
	paramJSON := ""
	if len(req.Parameters) > 0 {
		if b, err := json.Marshal(req.Parameters); err == nil {
			paramJSON = string(b)
		}
	}
	ep := req.Entrypoint
	if ep == "" {
		ep = InlineScriptFilename(req.Runtime)
	}
	payload := map[string]any{
		"execution_id":    req.ExecutionID,
		"runtime":         req.Runtime,
		"entrypoint":      ep,
		"inline_script":   req.InlineScript,
		"parameters_json": paramJSON,
		"input_files":     inputs,
		"timeout_seconds": int(timeout.Seconds()),
		"max_artifacts":   req.MaxArtifacts,
	}
	if len(req.PackageZipBytes) > 0 {
		payload["package_zip_base64"] = base64.StdEncoding.EncodeToString(req.PackageZipBytes)
	}
	rawBody, err := json.Marshal(payload)
	if err != nil {
		return nil, web.ErrUnprocessable("sandbox_request_invalid")
	}
	endpoint := strings.TrimRight(strings.TrimSpace(c.props.Sandbox.Endpoint), "/") + "/v1/execute"
	httpReq, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(rawBody))
	if err != nil {
		return nil, web.ErrServiceUnavailable("sandbox_unavailable")
	}
	httpReq.Header.Set("Content-Type", "application/json")
	httpReq.Header.Set("X-Sandbox-Token", strings.TrimSpace(c.props.Sandbox.AuthToken))

	resp, err := c.httpClient.Do(httpReq)
	if err != nil {
		return nil, web.ErrServiceUnavailable("sandbox_unavailable")
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, web.ErrServiceUnavailable("sandbox_execution_failed")
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, 96*1024*1024))
	if err != nil {
		return nil, web.ErrServiceUnavailable("sandbox_execution_failed")
	}
	var parsed struct {
		ExitCode  int    `json:"exit_code"`
		Stdout    string `json:"stdout"`
		Stderr    string `json:"stderr"`
		Output    string `json:"output"`
		Truncated bool   `json:"truncated"`
		TimedOut  bool   `json:"timed_out"`
		Artifacts []struct {
			Filename      string `json:"filename"`
			ContentBase64 string `json:"content_base64"`
		} `json:"artifacts"`
	}
	if err := json.Unmarshal(data, &parsed); err != nil {
		return nil, web.ErrServiceUnavailable("sandbox_response_invalid")
	}
	stdout := parsed.Stdout
	if stdout == "" && parsed.Output != "" {
		stdout = parsed.Output
	}
	arts := make([]SandboxArtifactFile, 0, len(parsed.Artifacts))
	for _, a := range parsed.Artifacts {
		b, err := base64.StdEncoding.DecodeString(a.ContentBase64)
		if err != nil {
			continue
		}
		arts = append(arts, SandboxArtifactFile{Filename: a.Filename, Content: b})
	}
	return &SandboxExecutionResult{
		ExitCode:  parsed.ExitCode,
		Stdout:    stdout,
		Stderr:    parsed.Stderr,
		Truncated: parsed.Truncated,
		TimedOut:  parsed.TimedOut,
		Artifacts: arts,
	}, nil
}

func extractZipToDir(zipBytes []byte, destDir string) error {
	zr, err := zip.NewReader(bytes.NewReader(zipBytes), int64(len(zipBytes)))
	if err != nil || len(zr.File) > skillrt.MaxZipEntries {
		return web.ErrUnprocessable("skill_package_invalid")
	}
	var expanded int64
	for _, f := range zr.File {
		if f.FileInfo().IsDir() {
			continue
		}
		if !f.Mode().IsRegular() {
			return web.ErrUnprocessable("skill_zip_path_invalid")
		}
		safeRel, err := skillrt.ValidateMemberPath(f.Name, false)
		if err != nil {
			return err
		}
		target := filepath.Join(destDir, filepath.FromSlash(safeRel))
		if err := os.MkdirAll(filepath.Dir(target), 0o700); err != nil {
			return err
		}
		rc, err := f.Open()
		if err != nil {
			return err
		}
		limit := min(int64(25*1024*1024), skillrt.MaxUncompressedSize-expanded)
		data, err := io.ReadAll(io.LimitReader(rc, limit+1))
		_ = rc.Close()
		if err != nil {
			return err
		}
		expanded += int64(len(data))
		if int64(len(data)) > limit {
			return web.ErrUnprocessable("skill_package_too_large")
		}
		if err := os.WriteFile(target, data, 0o600); err != nil {
			return err
		}
	}
	return nil
}

type limitedBuffer struct {
	buf *bytes.Buffer
	max int
}

func (l *limitedBuffer) Write(p []byte) (int, error) {
	rem := l.max - l.buf.Len()
	if rem > 0 {
		if len(p) > rem {
			l.buf.Write(p[:rem])
		} else {
			l.buf.Write(p)
		}
	}
	return len(p), nil
}
