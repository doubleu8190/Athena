package runtime

import (
	"context"
	"encoding/json"
	"errors"
	"path/filepath"
	"strings"
	"time"

	"athena-golang/src/common"
	"athena-golang/src/config"
	"athena-golang/src/config/typehandler"
	skillentity "athena-golang/src/skill/entity"
	skillrepository "athena-golang/src/skill/repository"
	"athena-golang/src/storage"
	"athena-golang/src/web"
)

// SandboxExecutionFn 解耦 skill/runtime 与 sandbox 包的脚本执行回调，避免循环依赖。
type SandboxExecutionFn func(
	ctx context.Context,
	executionID string,
	runtime string,
	packageZipBytes []byte,
	entrypoint string,
	parameters map[string]any,
	sessionID string,
	ownerID string,
	toolCallRecordID string,
	inputFileIDs []string,
) (stdout string, stderr string, exitCode int, artifacts []map[string]any, err error)

// SkillScriptExecutor 对应 SkillScriptExecutor.java，负责技能包脚本执行编排与审计记录落库。
type SkillScriptExecutor struct {
	executionRepository *skillrepository.SkillExecutionRepository
	objectStorage   *storage.ObjectStorageService
	sandboxRun      SandboxExecutionFn
}

func NewSkillScriptExecutor(
	executionRepository *skillrepository.SkillExecutionRepository,
	objectStorage *storage.ObjectStorageService,
	sandboxRun SandboxExecutionFn,
) *SkillScriptExecutor {
	return &SkillScriptExecutor{
		executionRepository: executionRepository,
		objectStorage:   objectStorage,
		sandboxRun:      sandboxRun,
	}
}

type ScriptExecutionOutput struct {
	ExecutionID string           `json:"execution_id"`
	Status      string           `json:"status"`
	ExitCode    int              `json:"exit_code"`
	Stdout      string           `json:"stdout"`
	Stderr      string           `json:"stderr"`
	Artifacts   []map[string]any `json:"artifacts"`
}

func (e *SkillScriptExecutor) Execute(
	ctx context.Context,
	runID, sessionID, ownerID, toolCallRecordID string,
	skill *skillentity.SkillEntity,
	version *skillentity.SkillVersionEntity,
	scriptPath string,
	parameters map[string]any,
	inputFileIDs []string,
) (*ScriptExecutionOutput, error) {
	if e.sandboxRun == nil || e.objectStorage == nil || e.executionRepository == nil {
		return nil, web.ErrServiceUnavailable("sandbox_unavailable")
	}
	if version == nil || version.ObjectKey == nil || *version.ObjectKey == "" {
		return nil, web.ErrUnprocessable("skill_package_missing")
	}
	safeScript, err := ValidateMemberPath(scriptPath, false)
	if err != nil {
		return nil, err
	}
	if !strings.HasPrefix(safeScript, "scripts/") || !supportedScriptExtension(safeScript) {
		return nil, web.ErrUnprocessable("skill_script_path_invalid")
	}
	declared := false
	if items, ok := version.Manifest["scripts"].([]any); ok {
		for _, item := range items {
			switch script := item.(type) {
			case string:
				declared = declared || script == safeScript
			case map[string]any:
				declared = declared || strFromMap(script, "path") == safeScript
			}
		}
	}
	if !declared {
		return nil, web.ErrNotFound("skill_script_not_found")
	}
	zipBytes, err := e.objectStorage.GetBytes(ctx, *version.ObjectKey, MaxPackageZipBytes)
	if err != nil {
		return nil, err
	}

	paramsJSON, err := json.Marshal(parameters)
	if err != nil {
		return nil, web.ErrUnprocessable("skill_parameter_invalid")
	}
	pythonVersion := ""
	execID := common.NewID("skexec")
	now := config.NowUTC()
	rec := &skillentity.SkillExecutionEntity{
		ID:               execID,
		RunID:            runID,
		SessionID:        sessionID,
		ToolCallRecordID: toolCallRecordID,
		SkillID:          skill.ID,
		SkillVersionID:   version.ID,
		ScriptPath:       safeScript,
		InputFileIDs:     append(typehandler.StringList{}, inputFileIDs...),
		ParametersSHA256: common.SHA256HexBytes(paramsJSON),
		Status:           "running",
		PythonVersion:    &pythonVersion,
		DependencyCheck:  typehandler.JSONMap{},
		ResultArtifacts:  typehandler.JSONList{},
		CreatedAt:        now,
	}
	if err := e.executionRepository.Insert(rec); err != nil {
		return nil, err
	}

	rt := inferScriptRuntime(safeScript)
	stdout, stderr, exitCode, artifacts, runErr := e.sandboxRun(
		ctx, execID, rt, zipBytes, safeScript, parameters, sessionID, ownerID, toolCallRecordID, inputFileIDs,
	)

	finishedAt := config.NowUTC()
	rec.FinishedAt = &finishedAt
	if runErr != nil {
		rec.Status = "failed"
		code := "skill_script_execution_failed"
		var domainErr *web.DomainError
		if errors.As(runErr, &domainErr) {
			code = domainErr.Code
		}
		rec.ErrorCode = &code
	} else if exitCode != 0 {
		rec.Status = "failed"
		code := "skill_script_nonzero_exit"
		rec.ErrorCode = &code
	} else {
		rec.Status = "succeeded"
	}

	combinedLog := stdout
	if stderr != "" {
		if combinedLog != "" {
			combinedLog += "\n--- STDERR ---\n"
		}
		combinedLog += stderr
	}
	logCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 10*time.Second)
	defer cancel()
	if len(combinedLog) > 512*1024 {
		rec.LogTruncated = true
		combinedLog = strings.ToValidUTF8(combinedLog[:512*1024], "")
	}
	if combinedLog != "" {
		logKey := "skill-logs/" + execID + ".log"
		if putErr := e.objectStorage.PutBytes(logCtx, logKey, []byte(combinedLog), "text/plain"); putErr == nil {
			rec.LogObjectKey = &logKey
		} else {
			code := "skill_log_write_failed"
			rec.LogErrorCode = &code
		}
	}
	if len(artifacts) > 0 {
		list := make([]any, 0, len(artifacts))
		for _, a := range artifacts {
			list = append(list, a)
		}
		rec.ResultArtifacts = typehandler.JSONList(list)
	}
	if err := e.executionRepository.UpdateByID(rec); err != nil {
		return nil, err
	}
	if runErr != nil {
		return nil, runErr
	}
	return &ScriptExecutionOutput{
		ExecutionID: execID,
		Status:      rec.Status,
		ExitCode:    exitCode,
		Stdout:      stdout,
		Stderr:      stderr,
		Artifacts:   artifacts,
	}, nil
}

func inferScriptRuntime(scriptPath string) string {
	switch strings.ToLower(filepath.Ext(scriptPath)) {
	case ".sh", ".bash":
		return "bash"
	case ".js", ".mjs", ".cjs":
		return "node"
	default:
		return "python"
	}
}
