package worker

import (
	mcpentity "athena-golang/src/mcp/entity"
	messageentity "athena-golang/src/message/entity"
	runentity "athena-golang/src/run/entity"
	sessionentity "athena-golang/src/session/entity"
	"context"
	"encoding/json"
	"errors"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"

	"athena-golang/src/common"
	"athena-golang/src/llm/client"
	"athena-golang/src/run/service"
	"athena-golang/src/sandbox"
)

func (w *RunWorker) persistToolBatch(ctx context.Context, r runentity.Run, calls []llmclient.ToolCall, mcp map[string]mcpentity.MCPTool, round int64, usage llmclient.TokenUsage) (bool, error) {
	pending := false
	err := w.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		if err := w.lockWorkerRun(tx, r); err != nil {
			return err
		}
		var session sessionentity.Session
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).First(&session, "id = ?", r.SessionID).Error; err != nil {
			return err
		}
		var sequence, ordinal int64
		if err := tx.Model(&messageentity.ExecutionMessage{}).Where("session_id = ?", r.SessionID).
			Select("COALESCE(MAX(sequence),0)").Scan(&sequence).Error; err != nil {
			return err
		}
		if err := tx.Model(&runentity.RunToolCall{}).Where("run_id = ?", r.ID).
			Select("COALESCE(MAX(ordinal),0)").Scan(&ordinal).Error; err != nil {
			return err
		}
		now := common.NowUTC()
		batchID := common.NewID("emsg")
		parts := make([]map[string]any, 0, len(calls))
		rows := make([]runentity.RunToolCall, 0, len(calls))
		for i, call := range calls {
			args := decodeToolArguments(call.Function.Arguments)
			var toolID *string
			kind, requiresApproval := "builtin", false
			var identityErr error
			if meta, ok := mcp[call.Function.Name]; ok {
				kind, toolID, requiresApproval = "mcp", &meta.ID, meta.RequiresApproval
				if args != nil {
					identityErr = bindMCPIdentity(ctx, tx, r.OwnerID, meta.InputSchemaJSON, args)
				}
			}
			if call.Function.Name == sandbox.ToolName {
				id := sandbox.ToolID
				toolID, requiresApproval = &id, w.sandboxToolEnabled
				if !w.sandboxToolEnabled {
					identityErr = errors.New("sandbox_isolation_required")
				}
			}
			row := runentity.RunToolCall{
				ID: common.NewID("rtc"), RunID: r.ID, SessionID: r.SessionID, ToolCallID: call.ID,
				Ordinal: ordinal + int64(i) + 1, ToolID: toolID, ToolKind: &kind, ModelName: call.Function.Name,
				ExecutionEpoch: r.ExecutionEpoch, Status: "approved", CallMessageID: batchID,
				Round: round, RequiresApproval: requiresApproval,
			}
			if row.ModelName == dispatchSubagentTool {
				id := "builtin_dispatch_subagents"
				row.ToolID = &id
			}
			if r.Depth > 0 && !allowedChildTool(r, call.Function.Name, mcp) {
				identityErr = errors.New("tool_not_found")
			}
			if row.ModelName == skillExecuteTool && args != nil && identityErr == nil {
				id := "builtin_skill_execute"
				row.ToolID = &id
				inv, err := w.resolveSkillInvocation(ctx, tx, r, args)
				if err != nil {
					identityErr = err
				} else {
					requiresApproval = inv.skill.ScriptRequiresApproval
					row.RequiresApproval = requiresApproval
					row.SafeSkillProjection = w.skillApprovalProjection(ctx, r, call.ID, inv)
				}
			}
			switch {
			case args == nil:
				row.Status, row.FinishedAt = "failed", &now
				row.Outcome = common.JSONMap{"error": "tool_arguments_invalid"}
			case identityErr != nil:
				row.Status, row.FinishedAt = "failed", &now
				row.Outcome = common.JSONMap{"error": identityErr.Error()}
			case requiresApproval:
				row.Status, row.RequestedAt, pending = "pending_approval", &now, true
			}
			parts = append(parts, map[string]any{
				"type": "tool_call", "tool_call_id": call.ID,
				"name": call.Function.Name, "arguments": args,
			})
			rows = append(rows, row)
		}
		raw, err := json.Marshal(parts)
		if err != nil {
			return err
		}
		if err := tx.Create(&messageentity.ExecutionMessage{
			ID: batchID, SessionID: r.SessionID, RunID: r.ID, ThreadID: r.ID, Sequence: sequence + 1,
			Role: "assistant", Parts: raw, CreatedAt: now, Metadata: common.JSONMap{},
		}).Error; err != nil {
			return err
		}
		if err := tx.Create(&rows).Error; err != nil {
			return err
		}
		if pending {
			return tx.Model(&runentity.Run{}).Where("id = ?", r.ID).Updates(map[string]any{
				"status": run.StatusWaitingForApproval, "updated_at": now, "usage": runUsage(usage),
			}).Error
		}
		return nil
	})
	return pending, err
}

func (w *RunWorker) lockWorkerRun(tx *gorm.DB, r runentity.Run) error {
	var current runentity.Run
	return tx.Clauses(clause.Locking{Strength: "UPDATE"}).
		First(&current, "id = ? AND status = ? AND worker_id = ? AND execution_epoch = ? AND lease_expires_at > now() AND cancel_requested_at IS NULL",
			r.ID, run.StatusRunning, w.workerID, r.ExecutionEpoch).Error
}

func (w *RunWorker) toolHistory(ctx context.Context, r runentity.Run, mcp map[string]mcpentity.MCPTool, minRound int64) ([]llmclient.ChatMessage, error) {
	var rows []runentity.RunToolCall
	if err := w.db.WithContext(ctx).Where("run_id = ? AND round >= ?", r.ID, minRound).
		Order("ordinal ASC").Find(&rows).Error; err != nil {
		return nil, err
	}
	var history []llmclient.ChatMessage
	waiting := false
	for offset := 0; offset < len(rows); {
		end := offset + 1
		for end < len(rows) && rows[end].CallMessageID == rows[offset].CallMessageID {
			end++
		}
		var msg messageentity.ExecutionMessage
		if err := w.db.WithContext(ctx).First(&msg, "id = ? AND run_id = ?", rows[offset].CallMessageID, r.ID).Error; err != nil {
			return nil, err
		}
		var parts []struct {
			ToolCallID string         `json:"tool_call_id"`
			Arguments  map[string]any `json:"arguments"`
		}
		if err := json.Unmarshal(msg.Parts, &parts); err != nil {
			return nil, err
		}
		args := make(map[string]map[string]any, len(parts))
		for _, part := range parts {
			args[part.ToolCallID] = part.Arguments
		}
		batch := rows[offset:end]
		assistant := llmclient.ChatMessage{Role: "assistant", ToolCalls: make([]llmclient.ToolCall, 0, len(batch))}
		results := make([]llmclient.ChatMessage, 0, len(batch))
		for _, row := range batch {
			rawArgs, err := json.Marshal(args[row.ToolCallID])
			if err != nil {
				return nil, err
			}
			call := llmclient.ToolCall{ID: row.ToolCallID, Type: "function", Function: llmclient.ToolCallFunction{
				Name: row.ModelName, Arguments: string(rawArgs),
			}}
			assistant.ToolCalls = append(assistant.ToolCalls, call)
			outcome, err := w.resolveToolCall(ctx, r, row, call, args[row.ToolCallID], mcp)
			if errors.Is(err, errWaitingForSubagents) {
				waiting = true
				continue
			}
			if err != nil {
				return nil, err
			}
			rawResult, err := json.Marshal(outcome)
			if err != nil {
				return nil, err
			}
			results = append(results, llmclient.ChatMessage{Role: "tool", ToolCallID: row.ToolCallID, Content: string(rawResult)})
		}
		history = append(history, assistant)
		history = append(history, results...)
		offset = end
	}
	if waiting {
		return nil, errWaitingForSubagents
	}
	return history, nil
}

func (w *RunWorker) resolveToolCall(ctx context.Context, r runentity.Run, row runentity.RunToolCall, call llmclient.ToolCall, args map[string]any, mcp map[string]mcpentity.MCPTool) (common.JSONMap, error) {
	switch row.Status {
	case "completed", "failed", "cancelled", "unknown":
		if row.ApprovalDecision != nil && *row.ApprovalDecision == "reject" {
			return common.JSONMap{"rejected": true, "reason": "user_rejected"}, nil
		}
		return row.Outcome, nil
	case "executing":
		if row.ModelName == dispatchSubagentTool && row.Outcome["sub_run_id"] != nil {
			return nil, errWaitingForSubagents
		}
		return nil, gorm.ErrRecordNotFound
	case "approved":
		if row.ModelName == dispatchSubagentTool {
			return w.dispatchSubagent(ctx, r, row, args)
		}
		// 保留经过审批的 MCP 元数据。执行前仍会走实时访问授权检查。
	default:
		return nil, gorm.ErrRecordNotFound
	}
	started := common.NowUTC()
	err := w.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		if err := w.lockWorkerRun(tx, r); err != nil {
			return err
		}
		claim := tx.Model(&runentity.RunToolCall{}).Where("id = ? AND status = 'approved'", row.ID).
			Updates(map[string]any{"status": "executing", "started_at": started, "execution_epoch": r.ExecutionEpoch})
		if claim.Error == nil && claim.RowsAffected == 0 {
			return gorm.ErrRecordNotFound
		}
		return claim.Error
	})
	if err != nil {
		return nil, err
	}

	var outcome common.JSONMap
	switch row.ModelName {
	case sandbox.ToolName:
		outcome = w.executeSandbox(ctx, r, row, args)
	case skillExecuteTool:
		outcome = w.executeSkillPackage(ctx, r, row, args)
	case "skill_load", "skill_read_resource":
		outcome = w.executeSkillRead(ctx, r, row.ModelName, args)
	default:
		raw := w.executeSingleTool(ctx, r.OwnerID, call, mcp)
		if json.Unmarshal([]byte(raw), &outcome) != nil || outcome == nil {
			outcome = common.JSONMap{"result": raw}
		}
	}
	status := "completed"
	if outcome["error"] != nil {
		status = "failed"
	}
	if ctx.Err() != nil {
		status = "unknown"
	}
	finish := w.db.WithContext(context.WithoutCancel(ctx)).Model(&runentity.RunToolCall{}).
		Where("id = ? AND status = 'executing' AND execution_epoch = ?", row.ID, r.ExecutionEpoch).
		Updates(map[string]any{"status": status, "finished_at": common.NowUTC(), "outcome": outcome})
	return outcome, finish.Error
}
