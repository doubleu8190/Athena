package worker

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"path"
	"strings"
	"time"

	"github.com/santhosh-tekuri/jsonschema/v6"
	"gorm.io/gorm"

	"athena-golang/src/common"
	llmclient "athena-golang/src/llm/client"
	runentity "athena-golang/src/run/entity"
	skillentity "athena-golang/src/skill/entity"
	skillrt "athena-golang/src/skill/runtime"
)

const skillExecuteTool = "skill_execute"

func skillExecuteDefinition() llmclient.ToolDefinition {
	return llmclient.ToolDefinition{Type: "function", Function: llmclient.ToolFunctionSchema{
		Name: skillExecuteTool, Description: "运行技能包清单中声明的脚本。先读取技能指南以获得脚本路径及参数要求。",
		Parameters: map[string]any{
			"type": "object", "required": []string{"slug", "script_path"}, "additionalProperties": false,
			"properties": map[string]any{
				"slug": map[string]string{"type": "string"}, "script_path": map[string]string{"type": "string"},
				"parameters": map[string]string{"type": "object"},
			},
		},
	}}
}

type skillSchemaLoader struct{}

func (skillSchemaLoader) Load(string) (any, error) {
	return nil, errors.New("skill schemas must be self-contained")
}

type skillInvocation struct {
	skill      *skillentity.Skill
	version    *skillentity.SkillVersion
	scriptPath string
	label      string
	purpose    string
	parameters map[string]any
}

func (w *RunWorker) resolveSkillInvocation(ctx context.Context, db *gorm.DB, r runentity.Run, args map[string]any) (*skillInvocation, error) {
	if w.sandbox == nil || w.store == nil {
		return nil, errors.New("skill_execution_unavailable")
	}
	skill, version, err := w.resolveSkill(ctx, db, r, args)
	if err != nil {
		return nil, err
	}
	entry, _ := args["script_path"].(string)
	if skill.Format != "package" || version.ObjectKey == nil || !strings.HasPrefix(entry, "scripts/") ||
		len(entry) > 512 || path.Clean(entry) != entry || strings.ContainsAny(entry, "\\\x00") {
		return nil, errors.New("skill_script_not_found")
	}
	parameters := map[string]any{}
	if arg, exists := args["parameters"]; exists {
		var ok bool
		if parameters, ok = arg.(map[string]any); !ok || parameters == nil {
			return nil, errors.New("skill_parameters_invalid")
		}
	}
	scripts, _ := version.Manifest["scripts"].([]any)
	for _, value := range scripts {
		script, _ := value.(map[string]any)
		if filename, _ := script["path"].(string); filename != entry {
			continue
		}
		if schema, ok := script["parameters"]; ok && schema != nil {
			compiler := jsonschema.NewCompiler()
			compiler.UseLoader(skillSchemaLoader{})
			const schemaID = "https://skill.local/parameters.json"
			if err := compiler.AddResource(schemaID, schema); err != nil {
				return nil, errors.New("skill_parameters_schema_invalid")
			}
			validator, err := compiler.Compile(schemaID)
			if err != nil {
				return nil, errors.New("skill_parameters_schema_invalid")
			}
			if err := validator.Validate(parameters); err != nil {
				return nil, errors.New("skill_parameters_invalid")
			}
		}
		label, _ := script["label"].(string)
		if label == "" {
			label = entry
		}
		purpose, _ := script["purpose"].(string)
		return &skillInvocation{skill: skill, version: version, label: label, purpose: purpose,
			scriptPath: entry, parameters: parameters}, nil
	}
	return nil, errors.New("skill_script_not_found")
}

func (w *RunWorker) skillApprovalProjection(ctx context.Context, r runentity.Run, callID string, inv *skillInvocation) common.JSONMap {
	var ids []string
	_ = json.Unmarshal(r.InputFileIDs, &ids)
	files := make([]map[string]any, 0, len(ids))
	canApprove := true
	var reason any
	for _, id := range ids {
		meta, err := w.files.GetRecord(ctx, r.SessionID, r.OwnerID, id)
		entry := map[string]any{"file_id": id, "filename": id, "available": false}
		if err == nil {
			entry["filename"], entry["mime_type"], entry["size_bytes"], entry["available"] = meta.Filename, meta.MimeType, meta.SizeBytes, true
		} else {
			canApprove, reason = false, "sandbox_input_file_invalid"
		}
		files = append(files, entry)
	}
	name, _ := inv.version.Manifest["name"].(string)
	if name == "" {
		name = inv.skill.Slug
	}
	return common.JSONMap{
		"call_id": callID, "skill_id": inv.skill.ID, "skill_version_id": inv.version.ID,
		"skill_name": name, "skill_version_label": inv.version.Label, "script_label": inv.label,
		"purpose": inv.purpose, "can_approve": canApprove, "unavailable_reason": reason, "input_files": files,
		"parameter_summary": []any{}, "hidden_parameter_count": len(inv.parameters),
	}
}

func (w *RunWorker) executeSkillPackage(ctx context.Context, r runentity.Run, call runentity.RunToolCall, args map[string]any) common.JSONMap {
	inv, err := w.resolveSkillInvocation(ctx, w.db, r, args)
	if err != nil {
		return common.JSONMap{"error": err.Error()}
	}
	if call.SafeSkillProjection["skill_version_id"] != inv.version.ID ||
		(inv.skill.ScriptRequiresApproval && (call.ApprovalDecision == nil || *call.ApprovalDecision != "approve")) {
		return common.JSONMap{"error": "skill_execution_approval_required"}
	}
	var ids []string
	_ = json.Unmarshal(r.InputFileIDs, &ids)
	inputs, err := w.sandboxInputs(ctx, r, ids)
	if err != nil {
		return common.JSONMap{"error": err.Error()}
	}
	stream, _, err := w.store.GetObject(ctx, *inv.version.ObjectKey)
	if err != nil {
		return common.JSONMap{"error": "skill_package_unavailable"}
	}
	defer stream.Close()
	archive, err := io.ReadAll(io.LimitReader(stream, skillrt.MaxSkillZipBytes+1))
	digest := sha256.Sum256(archive)
	if err != nil || len(archive) > skillrt.MaxSkillZipBytes || hex.EncodeToString(digest[:]) != inv.version.PackageSHA256 {
		return common.JSONMap{"error": "skill_package_invalid"}
	}
	parameters, err := json.Marshal(inv.parameters)
	if err != nil {
		return common.JSONMap{"error": "skill_parameters_invalid"}
	}
	inputIDs, _ := json.Marshal(ids)
	if ids == nil {
		inputIDs = []byte("[]")
	}
	hash := sha256.Sum256(parameters)
	record := skillentity.SkillExecution{
		ID: common.NewID("skexec"), RunID: r.ID, SessionID: r.SessionID, ToolCallRecordID: call.ID,
		SkillID: inv.skill.ID, SkillVersionID: inv.version.ID, ScriptPath: inv.scriptPath, InputFileIDs: inputIDs,
		ParametersSHA256: hex.EncodeToString(hash[:]), DependencyCheck: inv.version.DependencyCheck,
		PythonVersion: "sandbox", Status: "running", ResultArtifacts: common.JSONRaw("[]"), CreatedAt: common.NowUTC(),
	}
	if record.DependencyCheck == nil {
		record.DependencyCheck = common.JSONMap{}
	}
	if err := w.db.WithContext(ctx).Create(&record).Error; err != nil {
		return common.JSONMap{"error": "skill_execution_failed"}
	}
	result, err := w.sandbox.ExecutePackage(ctx, inv.scriptPath, archive, parameters, inputs)
	outcome := common.JSONMap{"error": "skill_execution_failed"}
	updates := map[string]any{"status": "failed"}
	if err == nil {
		outcome = w.sandboxOutcome(ctx, r, call, result)
		outcome["execution_id"] = record.ID
		outcome["skill_id"] = inv.skill.ID
		outcome["script_path"] = inv.scriptPath
		artifactJSON, _ := json.Marshal(outcome["artifacts"])
		updates["result_artifacts"] = common.JSONRaw(artifactJSON)
		updates["log_truncated"] = result.Truncated
		logKey := "skills/executions/" + record.ID + "/output.log"
		if saveErr := w.store.PutBytes(ctx, logKey, []byte(result.Output), "text/plain; charset=utf-8"); saveErr == nil {
			updates["log_object_key"] = logKey
		} else {
			updates["log_error_code"] = "file_storage_unavailable"
		}
	}
	if ctx.Err() != nil {
		updates["status"] = "unknown"
	} else if code, failed := outcome["error"]; failed {
		updates["error_code"] = code
		outcome["status"] = "failed"
	} else {
		updates["status"] = "succeeded"
		outcome["summary"] = "技能脚本执行成功"
	}
	updates["finished_at"] = common.NowUTC()
	finalizeCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
	defer cancel()
	if err := w.db.WithContext(finalizeCtx).Model(&record).Updates(updates).Error; err != nil {
		return common.JSONMap{"error": "skill_execution_record_failed"}
	}
	return outcome
}
