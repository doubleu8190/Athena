package sandbox

import (
	"context"
	"time"

	"athena-golang/src/common"
	"athena-golang/src/config"
	fileservice "athena-golang/src/file/service"
	"athena-golang/src/web"
)

// SandboxWorkspaceService 负责为沙盒收集会话输入文件并回收产出文件为 session_files。
type SandboxWorkspaceService struct {
	fileService *fileservice.SessionFileService
	props       *config.AthenaProperties
}

func NewSandboxWorkspaceService(fileService *fileservice.SessionFileService, props *config.AthenaProperties) *SandboxWorkspaceService {
	return &SandboxWorkspaceService{fileService: fileService, props: props}
}

func (w *SandboxWorkspaceService) CollectInputFiles(ctx context.Context, sessionID, ownerID string, fileIDs []string) ([]SandboxInputFile, error) {
	if len(fileIDs) == 0 || w.fileService == nil {
		return nil, nil
	}
	var out []SandboxInputFile
	for _, fid := range fileIDs {
		dl, err := w.fileService.OpenDownload(ctx, sessionID, ownerID, fid)
		if err != nil {
			return nil, err
		}
		buf := make([]byte, 0, min(dl.File.SizeBytes, 20*1024*1024))
		tmp := make([]byte, 32*1024)
		for {
			n, rErr := dl.Stream.Read(tmp)
			if n > 0 {
				buf = append(buf, tmp[:n]...)
			}
			if rErr != nil {
				break
			}
		}
		_ = dl.Stream.Close()
		out = append(out, SandboxInputFile{Filename: dl.File.Filename, Content: buf})
	}
	return out, nil
}

func (w *SandboxWorkspaceService) PersistArtifacts(ctx context.Context, sessionID, ownerID, callID string, artifacts []SandboxArtifactFile) ([]map[string]any, error) {
	if len(artifacts) == 0 || w.fileService == nil {
		return nil, nil
	}
	out := make([]map[string]any, 0, len(artifacts))
	for i, art := range artifacts {
		saved, err := w.fileService.SaveArtifact(ctx, sessionID, ownerID, callID, i, art.Filename, art.Content)
		if err != nil {
			continue
		}
		out = append(out, map[string]any{
			"file_id":    saved.ID,
			"filename":   saved.Filename,
			"mime_type":  saved.MimeType,
			"size_bytes": saved.SizeBytes,
		})
	}
	return out, nil
}

// SandboxToolExecutor 对应 SandboxToolExecutor.java，执行 sandbox_execute 内置工具。
type SandboxToolExecutor struct {
	client    SandboxExecutionClient
	workspace *SandboxWorkspaceService
	props     *config.AthenaProperties
}

func NewSandboxToolExecutor(client SandboxExecutionClient, workspace *SandboxWorkspaceService, props *config.AthenaProperties) *SandboxToolExecutor {
	return &SandboxToolExecutor{client: client, workspace: workspace, props: props}
}

func (e *SandboxToolExecutor) IsToolEnabled() bool {
	return e.props != nil && e.props.Sandbox.ToolEnabled && e.client != nil && e.client.IsIsolatedRuntimeAvailable()
}

func (e *SandboxToolExecutor) ExecuteInlineScript(
	ctx context.Context,
	sessionID, ownerID, callID string,
	runtime string,
	script string,
	inputFileIDs []string,
	timeoutSeconds int,
) (map[string]any, error) {
	if !e.IsToolEnabled() {
		return nil, web.ErrServiceUnavailable("sandbox_tool_disabled")
	}
	if len(script) == 0 || len(script) > MaxInlineScriptBytes {
		return nil, web.ErrUnprocessable("sandbox_script_invalid")
	}
	rt, err := NormalizeRuntime(runtime)
	if err != nil {
		return nil, err
	}
	inputs, err := e.workspace.CollectInputFiles(ctx, sessionID, ownerID, inputFileIDs)
	if err != nil {
		return nil, err
	}
	timeout := time.Duration(e.props.Sandbox.TimeoutSeconds) * time.Second
	if timeoutSeconds > 0 {
		timeout = time.Duration(min(timeoutSeconds, e.props.Sandbox.MaxTimeoutSeconds)) * time.Second
	}
	res, err := e.client.Execute(&SandboxExecutionRequest{
		ExecutionID:            common.NewID("sbxexec"),
		Runtime:                rt,
		InlineScript:           script,
		InputFiles:             inputs,
		Timeout:                timeout,
		MaxArtifactBytes:       e.props.Sandbox.MaxArtifactBytes,
		MaxArtifactsTotalBytes: e.props.Sandbox.MaxArtifactsTotalBytes,
		MaxArtifacts:           e.props.Sandbox.MaxArtifacts,
	})
	if err != nil {
		return nil, err
	}
	savedArts, _ := e.workspace.PersistArtifacts(ctx, sessionID, ownerID, callID, res.Artifacts)
	return map[string]any{
		"exit_code": res.ExitCode,
		"stdout":    res.Stdout,
		"stderr":    res.Stderr,
		"timed_out": res.TimedOut,
		"artifacts": savedArts,
	}, nil
}

// ExecuteSkillPackage 供 skill/runtime.SkillScriptExecutor 回调使用。
func (e *SandboxToolExecutor) ExecuteSkillPackage(
	ctx context.Context,
	executionID, runtime string,
	packageZipBytes []byte,
	entrypoint string,
	parameters map[string]any,
	sessionID, ownerID, toolCallRecordID string,
	inputFileIDs []string,
) (string, string, int, []map[string]any, error) {
	if e.client == nil {
		return "", "", -1, nil, web.ErrServiceUnavailable("sandbox_unavailable")
	}
	inputs, err := e.workspace.CollectInputFiles(ctx, sessionID, ownerID, inputFileIDs)
	if err != nil {
		return "", "", -1, nil, err
	}
	timeout := 60 * time.Second
	if e.props != nil && e.props.Sandbox.TimeoutSeconds > 0 {
		timeout = time.Duration(e.props.Sandbox.TimeoutSeconds) * time.Second
	}
	res, err := e.client.Execute(&SandboxExecutionRequest{
		ExecutionID:     executionID,
		Runtime:         runtime,
		PackageZipBytes: packageZipBytes,
		Entrypoint:      entrypoint,
		Parameters:      parameters,
		InputFiles:      inputs,
		Timeout:         timeout,
	})
	if err != nil {
		return "", "", -1, nil, err
	}
	arts, _ := e.workspace.PersistArtifacts(ctx, sessionID, ownerID, toolCallRecordID, res.Artifacts)
	return res.Stdout, res.Stderr, res.ExitCode, arts, nil
}
