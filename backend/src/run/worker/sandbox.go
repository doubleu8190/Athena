package worker

import (
	runentity "athena-golang/src/run/entity"
	"context"
	"encoding/json"
	"errors"
	"io"
	"strings"

	"athena-golang/src/common"
	"athena-golang/src/config"
	"athena-golang/src/file/service"
	"athena-golang/src/llm/client"
	"athena-golang/src/sandbox"
)

func (w *RunWorker) ConfigureSandbox(cfg config.SandboxSettings, files *file.SessionFileService) error {
	if (cfg.Mode != "" && cfg.Mode != "remote") || (!cfg.Enabled && cfg.Endpoint == "") {
		return nil
	}
	client, err := sandbox.NewClient(cfg.Endpoint, cfg.AuthToken, cfg.TimeoutSeconds, cfg.MaxTimeoutSeconds)
	if err != nil {
		return err
	}
	w.sandbox = client
	w.sandboxToolEnabled = cfg.Enabled
	w.files = files
	return nil
}

func sandboxDefinition() llmclient.ToolDefinition {
	return llmclient.ToolDefinition{
		Type: "function",
		Function: llmclient.ToolFunctionSchema{
			Name: sandbox.ToolName, Description: "经用户审批后在隔离沙盒中执行脚本，可读取本次会话附件并生成文件。",
			Parameters: map[string]any{
				"type": "object", "required": []string{"script", "purpose"},
				"properties": map[string]any{
					"runtime":         map[string]any{"type": "string", "enum": []string{"python", "bash", "sh", "node", "auto"}},
					"script":          map[string]any{"type": "string", "maxLength": 64000},
					"purpose":         map[string]any{"type": "string"},
					"input_file_ids":  map[string]any{"type": "array", "items": map[string]string{"type": "string"}},
					"timeout_seconds": map[string]any{"type": "integer", "minimum": 1},
				},
			},
		},
	}
}

func (w *RunWorker) executeSandbox(ctx context.Context, r runentity.Run, call runentity.RunToolCall, args map[string]any) common.JSONMap {
	if w.sandbox == nil || !w.sandboxToolEnabled {
		return common.JSONMap{"error": "sandbox_isolation_required"}
	}
	approval := sandbox.ProjectApproval(args, r)
	if !approval.CanApprove || call.ApprovedPayloadSHA256 == nil ||
		!strings.EqualFold(*call.ApprovedPayloadSHA256, approval.SHA256) {
		return common.JSONMap{"error": "sandbox_approval_hash_mismatch"}
	}
	inputs, err := w.sandboxInputs(ctx, r, approval.InputIDs)
	if err != nil {
		return common.JSONMap{"error": err.Error()}
	}
	result, err := w.sandbox.Execute(ctx, approval, inputs)
	if err != nil {
		return common.JSONMap{"error": "sandbox_execution_failed"}
	}
	return w.sandboxOutcome(ctx, r, call, result)
}

func (w *RunWorker) sandboxInputs(ctx context.Context, r runentity.Run, ids []string) ([]sandbox.InputFile, error) {
	const maxInputBytes = 40 << 20
	totalBytes := 0
	inputs := make([]sandbox.InputFile, 0, len(ids))
	for _, id := range ids {
		input, err := w.files.GetRecord(ctx, r.SessionID, r.OwnerID, id)
		if err != nil || input.SizeBytes > int64(maxInputBytes-totalBytes) {
			return nil, errors.New("sandbox_input_file_invalid")
		}
		rc, err := w.files.OpenDownload(ctx, input)
		if err != nil {
			return nil, errors.New("sandbox_input_file_unavailable")
		}
		content, err := io.ReadAll(io.LimitReader(rc, int64(maxInputBytes-totalBytes+1)))
		rc.Close()
		if err != nil || len(content) > maxInputBytes-totalBytes {
			return nil, errors.New("sandbox_input_file_invalid")
		}
		totalBytes += len(content)
		inputs = append(inputs, sandbox.InputFile{Filename: input.Filename, Content: content})
	}
	return inputs, nil
}

func (w *RunWorker) sandboxOutcome(ctx context.Context, r runentity.Run, call runentity.RunToolCall, result *sandbox.Result) common.JSONMap {
	var artifacts = []map[string]any{}
	artifactsTruncated := result.ArtifactsTruncated
	for index, artifact := range result.Artifacts {
		if int64(len(artifact.Content)) != artifact.Size {
			artifactsTruncated = true
			continue
		}
		saved, err := w.files.SaveArtifact(ctx, r.SessionID, r.OwnerID, call.ID, index, artifact.Filename, artifact.Content)
		if err != nil {
			artifactsTruncated = true
			continue
		}
		artifacts = append(artifacts, map[string]any{
			"file_id": saved.ID, "filename": saved.Filename, "mime_type": saved.MimeType,
			"size_bytes": saved.SizeBytes, "output_index": index,
		})
	}
	output := []rune(result.Output)
	outcome := common.JSONMap{
		"status": "ok", "execution_id": result.ExecutionID, "exit_code": *result.ExitCode,
		"output": string(output[:min(len(output), 32000)]), "truncated": result.Truncated || len(output) > 32000,
		"artifacts": artifacts, "artifacts_truncated": artifactsTruncated,
	}
	switch {
	case result.TimedOut:
		outcome["error"] = "sandbox_execution_timeout"
	case *result.ExitCode != 0:
		outcome["error"] = "sandbox_execution_failed"
	}
	return outcome
}

func decodeToolArguments(raw string) map[string]any {
	args := map[string]any{}
	if strings.TrimSpace(raw) != "" && json.Unmarshal([]byte(raw), &args) != nil {
		return nil
	}
	return args
}
