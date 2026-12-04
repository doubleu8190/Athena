package worker

import (
	"context"
	"encoding/json"
	"errors"
	"slices"
	"strings"
	"time"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"

	"athena-golang/src/access/service"
	"athena-golang/src/common"
	llmclient "athena-golang/src/llm/client"
	llmentity "athena-golang/src/llm/entity"
	mcpentity "athena-golang/src/mcp/entity"
	messageentity "athena-golang/src/message/entity"
	runentity "athena-golang/src/run/entity"
	"athena-golang/src/run/service"
	sessionentity "athena-golang/src/session/entity"
	subagententity "athena-golang/src/subagent/entity"
)

const dispatchSubagentTool = "dispatch_subagents"

var errWaitingForSubagents = errors.New("waiting for subagents")

func (w *RunWorker) subagentTools(ctx context.Context, r runentity.Run, defs []llmclient.ToolDefinition, mcp map[string]mcpentity.MCPTool) []llmclient.ToolDefinition {
	if r.Depth > 0 {
		return slices.DeleteFunc(defs, func(def llmclient.ToolDefinition) bool {
			return !allowedChildTool(r, def.Function.Name, mcp)
		})
	}
	if w.access == nil {
		return defs
	}
	var agents []subagententity.Subagent
	if err := w.db.WithContext(ctx).Where("enabled AND deleted_at IS NULL").Order("slug ASC").Find(&agents).Error; err != nil {
		return defs
	}
	identity, err := w.access.GetUserSnapshot(ctx, r.OwnerID)
	if err != nil {
		return defs
	}
	var hints []string
	for _, agent := range agents {
		if ok, _ := w.access.CanReadTarget(ctx, r.OwnerID, subagentTarget(agent), identity); ok {
			hints = append(hints, agent.Slug+"（"+strings.Join(strings.Fields(agent.Name), " ")+"）")
		}
	}
	if len(hints) == 0 {
		return defs
	}
	return append(defs, llmclient.ToolDefinition{Type: "function", Function: llmclient.ToolFunctionSchema{
		Name: dispatchSubagentTool, Description: "委派独立子任务。可用子智能体：" + strings.Join(hints, "、"),
		Parameters: map[string]any{
			"type": "object", "required": []string{"subagent_slug", "task"}, "additionalProperties": false,
			"properties": map[string]any{"subagent_slug": map[string]string{"type": "string"}, "task": map[string]string{"type": "string"}},
		},
	}})
}

func allowedChildTool(r runentity.Run, name string, mcp map[string]mcpentity.MCPTool) bool {
	if name == dispatchSubagentTool || name == "sandbox_execute" {
		return false
	}
	var allowed []string
	_ = json.Unmarshal(r.ToolSnapshot, &allowed)
	if meta, ok := mcp[name]; ok {
		return slices.Contains(allowed, meta.ID)
	}
	if name == "search_knowledge" {
		return slices.Contains(allowed, "builtin_knowledge_search") || slices.Contains(allowed, "builtin_search_knowledge")
	}
	return slices.Contains(allowed, "builtin_"+name)
}

func subagentTarget(agent subagententity.Subagent) access.ResourceAccessTarget {
	return access.ResourceAccessTarget{ResourceType: access.ResourceSubagent, ResourceID: agent.ID,
		VisibilityScope: access.VisibilityScope(agent.VisibilityScope), OwnerDepartmentID: agent.OwnerDepartmentID}
}

func (w *RunWorker) dispatchSubagent(ctx context.Context, parent runentity.Run, row runentity.RunToolCall, args map[string]any) (common.JSONMap, error) {
	var outcome common.JSONMap
	err := w.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		if err := w.lockWorkerRun(tx, parent); err != nil {
			return err
		}
		now := common.NowUTC()
		fail := func(code string) error {
			outcome = common.JSONMap{"error": code}
			return tx.Model(&row).Updates(map[string]any{
				"status": "failed", "safe_error_code": code, "finished_at": now, "outcome": outcome,
			}).Error
		}
		if parent.Depth != 0 {
			return fail("subagent_max_depth_exceeded")
		}
		slug, _ := args["subagent_slug"].(string)
		task, _ := args["task"].(string)
		slug, task = strings.TrimSpace(slug), strings.TrimSpace(task)
		if slug == "" || task == "" {
			return fail("subagent_dispatch_invalid")
		}
		var agent subagententity.Subagent
		if err := tx.First(&agent, "slug = ? AND enabled AND deleted_at IS NULL", slug).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return fail("subagent_not_found")
			}
			return err
		}
		allowed, err := access.NewAccessPolicyService(tx).CanReadTarget(ctx, parent.OwnerID, subagentTarget(agent), nil)
		if err != nil {
			return err
		}
		if !allowed {
			return fail("subagent_not_found")
		}
		var count, roundCount int64
		if err := tx.Model(&runentity.Run{}).Where("parent_run_id = ?", parent.ID).Count(&count).Error; err != nil {
			return err
		}
		if count >= 10 {
			return fail("subagent_total_dispatch_limit_exceeded")
		}
		if err := tx.Table("runs AS child").Joins("JOIN run_tool_calls AS call ON call.run_id = child.parent_run_id AND call.tool_call_id = child.parent_tool_call_id").
			Where("child.parent_run_id = ? AND call.round = ?", parent.ID, row.Round).Count(&roundCount).Error; err != nil {
			return err
		}
		if roundCount >= 5 {
			return fail("subagent_round_dispatch_limit_exceeded")
		}
		profile := parent.ModelConfigVersionID
		snapshot := parent.ModelSnapshotJSON
		if agent.ModelProfileID != nil {
			var model llmentity.LLMModelProfileVersion
			if err := tx.First(&model, "id = ? AND enabled AND deleted_at IS NULL", *agent.ModelProfileID).Error; err != nil {
				if errors.Is(err, gorm.ErrRecordNotFound) {
					return fail("model_profile_not_found")
				}
				return err
			}
			profile = model.ID
			snapshot = common.JSONMap{"id": model.ID, "model": model.Model, "name": model.Name, "version": model.Version,
				"supports_vision": model.SupportsVision, "scenario_label": model.ScenarioLabel}
		}
		child := runentity.Run{
			ID: common.NewID("run"), SessionID: parent.SessionID, OwnerID: parent.OwnerID,
			Status: run.StatusQueued, TriggerMessageID: parent.TriggerMessageID, ContextCutoffSequence: parent.ContextCutoffSequence,
			ModelConfigVersionID: profile, ModelSnapshotJSON: snapshot, MainPromptVersionID: parent.MainPromptVersionID,
			CompressionPromptVersionID: parent.CompressionPromptVersionID, AuthSessionID: parent.AuthSessionID, ToolSnapshot: agent.AllowedToolIDs,
			InputFileIDs: common.JSONRaw("[]"), Usage: common.JSONMap{},
			ParentRunID: &parent.ID, RootRunID: &parent.ID, ParentToolCallID: &row.ToolCallID, Depth: 1,
			SubagentProfileID: &agent.ID, SubagentSlug: &agent.Slug, SubagentName: &agent.Name, SubagentSystemPrompt: &agent.SystemPrompt,
			MaxLLMRequests: agent.MaxLLMRequests, TimeoutSeconds: agent.TimeoutSeconds,
			QueuedAt: now, CreatedAt: now, UpdatedAt: now,
		}
		if err := tx.Create(&child).Error; err != nil {
			return err
		}
		if err := writeChildMessage(tx, child, "user", task); err != nil {
			return err
		}
		summary := []rune(strings.Join(strings.Fields(task), " "))
		outcome = common.JSONMap{"status": "unknown", "sub_run_id": child.ID, "subagent_slug": slug,
			"subagent_name": agent.Name, "task_index": count + 1, "summary": string(summary[:min(120, len(summary))])}
		if err := tx.Model(&row).Updates(map[string]any{"status": "executing", "started_at": now, "outcome": outcome}).Error; err != nil {
			return err
		}
		return nil
	})
	if err == nil && outcome["sub_run_id"] != nil {
		return nil, errWaitingForSubagents
	}
	return outcome, err
}

func writeChildMessage(tx *gorm.DB, r runentity.Run, role, text string) error {
	var session sessionentity.Session
	if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).First(&session, "id = ?", r.SessionID).Error; err != nil {
		return err
	}
	var seq int64
	if err := tx.Model(&messageentity.ExecutionMessage{}).Where("session_id = ?", r.SessionID).
		Select("COALESCE(MAX(sequence), 0)").Scan(&seq).Error; err != nil {
		return err
	}
	data, err := json.Marshal([]map[string]string{{"type": "text", "text": text}})
	if err != nil {
		return err
	}
	return tx.Create(&messageentity.ExecutionMessage{ID: common.NewID("emsg"), SessionID: r.SessionID, RunID: r.ID,
		ThreadID: r.ID, Sequence: seq + 1, Role: role, Parts: data, Metadata: common.JSONMap{}, CreatedAt: common.NowUTC()}).Error
}

func (w *RunWorker) childContext(ctx context.Context, r runentity.Run) ([]llmclient.ChatMessage, error) {
	var tasks []messageentity.ExecutionMessage
	if err := w.db.WithContext(ctx).Where("run_id = ? AND role = 'user'", r.ID).
		Order("sequence ASC").Find(&tasks).Error; err != nil {
		return nil, err
	}
	if len(tasks) == 0 {
		return nil, errors.New("subagent task is missing")
	}
	prompt := "仅完成父 Run 委派的子任务。"
	if r.SubagentSystemPrompt != nil {
		prompt = *r.SubagentSystemPrompt
	}
	messages := []llmclient.ChatMessage{{Role: "system", Content: prompt}}
	for _, task := range tasks {
		messages = append(messages, llmclient.ChatMessage{
			Role: "user", Content: conversationText(messageentity.ConversationMessage{Parts: task.Parts}),
		})
	}
	return messages, nil
}

func (w *RunWorker) suspendForSubagents(ctx context.Context, parent runentity.Run, usage llmclient.TokenUsage) error {
	err := w.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		if err := w.lockWorkerRun(tx, parent); err != nil {
			return err
		}
		return tx.Model(&parent).Updates(map[string]any{"status": run.StatusWaitingForSubagents,
			"worker_id": nil, "lease_expires_at": nil, "updated_at": common.NowUTC(), "usage": runUsage(usage)}).Error
	})
	if err == nil {
		w.stream.PublishEvent(ctx, parent.ID, run.RunStreamEvent{Type: "snapshot"})
	}
	return err
}

func (w *RunWorker) reconcileSubagents(ctx context.Context) {
	var ids []string
	if err := w.db.WithContext(ctx).Model(&runentity.Run{}).Where("status = ?", run.StatusWaitingForSubagents).
		Order("updated_at").Limit(100).Pluck("id", &ids).Error; err != nil {
		return
	}
	for _, id := range ids {
		w.reconcileSubagentParent(ctx, id)
	}
}

func (w *RunWorker) reconcileSubagentParent(ctx context.Context, id string) {
	changed := false
	err := w.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var parent runentity.Run
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).First(&parent, "id = ? AND status = ?", id, run.StatusWaitingForSubagents).Error; err != nil {
			return err
		}
		var children []runentity.Run
		if err := tx.Where("parent_run_id = ?", id).Find(&children).Error; err != nil {
			return err
		}
		now := common.NowUTC()
		for _, child := range children {
			if child.Status != run.StatusCompleted && child.Status != run.StatusFailed && child.Status != run.StatusCancelled {
				continue
			}
			status := "completed"
			result := common.JSONMap{"status": "ok"}
			if child.Status != run.StatusCompleted {
				status = "failed"
				result = common.JSONMap{"status": "error", "error": "subagent_execution_failed"}
				if child.SafeErrorCode != nil {
					result["error"] = *child.SafeErrorCode
				}
			} else {
				var msg messageentity.ExecutionMessage
				err := tx.Where("run_id = ? AND role = 'assistant' AND source_message_id IS NULL", child.ID).
					Order("sequence DESC").First(&msg).Error
				if err != nil {
					return err
				}
				result["output"] = conversationText(messageentity.ConversationMessage{Parts: msg.Parts})
			}
			raw, err := json.Marshal(result)
			if err != nil {
				return err
			}
			if err := tx.Model(&runentity.RunToolCall{}).
				Where("run_id = ? AND tool_call_id = ? AND status = 'executing'", id, child.ParentToolCallID).
				Updates(map[string]any{"status": status, "finished_at": now,
					"outcome": gorm.Expr("COALESCE(outcome, '{}'::jsonb) || ?::jsonb", string(raw))}).Error; err != nil {
				return err
			}
		}
		var pending int64
		if err := tx.Model(&runentity.RunToolCall{}).Where("run_id = ? AND model_name = ? AND status = 'executing'", id, dispatchSubagentTool).
			Count(&pending).Error; err != nil {
			return err
		}
		if pending > 0 {
			return tx.Model(&parent).Update("updated_at", now).Error
		}
		changed = true
		return tx.Model(&parent).Updates(map[string]any{"status": run.StatusQueued, "queued_at": now, "updated_at": now}).Error
	})
	if err == nil && changed {
		w.stream.PublishEvent(ctx, id, run.RunStreamEvent{Type: "snapshot"})
	}
}

func runUsage(usage llmclient.TokenUsage) common.JSONMap {
	return common.JSONMap{"prompt_tokens": usage.PromptTokens, "completion_tokens": usage.CompletionTokens,
		"total_tokens": usage.TotalTokens + usage.CompressionTokens, "compression_tokens": usage.CompressionTokens}
}

func subagentDeadline(defaultDuration time.Duration, r runentity.Run) time.Duration {
	if r.TimeoutSeconds == nil {
		return defaultDuration
	}
	return time.Duration(*r.TimeoutSeconds) * time.Second
}
