package run

import (
	llmentity "athena-golang/src/llm/entity"
	mcpentity "athena-golang/src/mcp/entity"
	messageentity "athena-golang/src/message/entity"
	projectentity "athena-golang/src/project/entity"
	runentity "athena-golang/src/run/entity"
	sessionentity "athena-golang/src/session/entity"
	systempromptentity "athena-golang/src/systemprompt/entity"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"time"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"

	"athena-golang/src/access/service"
	"athena-golang/src/common"
	"athena-golang/src/sandbox"
	"athena-golang/src/skill/service"
	"athena-golang/src/tool/service"
)

// SubmitInput 提交 Run 入参。
type SubmitInput struct {
	RequestID        string
	Text             string
	SkillIDs         []string
	InputFileIDs     []string
	KnowledgeBaseIDs []string
	HasKBOverride    bool
	ModelProfileID   *string
	AuthSessionID    string
}

// RunService Run 全生命周期管理服务。
type RunService struct {
	db *gorm.DB
}

// NewRunService 创建 RunService。
func NewRunService(db *gorm.DB) *RunService {
	return &RunService{db: db}
}

func (s *RunService) ensureSessionOwner(ctx context.Context, tx *gorm.DB, sessionID, userID string) (*sessionentity.Session, error) {
	var sess sessionentity.Session
	if err := tx.WithContext(ctx).
		Where("id = ? AND owner_id = ? AND deleted_time IS NULL", sessionID, userID).
		First(&sess).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "session_not_found")
		}
		return nil, err
	}
	return &sess, nil
}

func toRunDTO(r runentity.Run) RunDTO {
	var fileIDs, kbIDs []string
	_ = json.Unmarshal(r.InputFileIDs, &fileIDs)
	_ = json.Unmarshal(r.KnowledgeBaseIDs, &kbIDs)
	if fileIDs == nil {
		fileIDs = []string{}
	}
	var skillSnapshot json.RawMessage
	if strings.HasPrefix(strings.TrimSpace(string(r.SkillSnapshot)), "{") {
		skillSnapshot = json.RawMessage(r.SkillSnapshot)
	}
	snap := map[string]any{}
	for _, key := range []string{"id", "model", "name", "scenario_label", "supports_vision", "version"} {
		snap[key] = r.ModelSnapshotJSON[key]
	}
	usage := map[string]any{
		"input_tokens": r.Usage["prompt_tokens"], "output_tokens": r.Usage["completion_tokens"],
		"total_tokens": r.Usage["total_tokens"], "answer_tokens": r.Usage["completion_tokens"],
		"compression_tokens": nil, "attempts": []any{}, "complete": !IsActiveRunStatus(r.Status),
	}
	for _, key := range []string{"input_tokens", "output_tokens", "answer_tokens", "compression_tokens", "attempts", "complete"} {
		if val, ok := r.Usage[key]; ok {
			usage[key] = val
		}
	}
	return RunDTO{
		AssistantMessageID: r.ReportMessageID, ContextCutoffSequence: r.ContextCutoffSequence,
		CancelRequestedAt: r.CancelRequestedAt, ModelConfigVersionID: r.ModelConfigVersionID,
		RetryOfRunID: r.RetryOfRunID, InputFileIDs: fileIDs, KnowledgeBaseIDs: kbIDs,
		ParentRunID: r.ParentRunID, RootRunID: r.RootRunID, ParentToolCallID: r.ParentToolCallID,
		Depth: r.Depth, SubagentProfileID: r.SubagentProfileID, SubagentSlug: r.SubagentSlug, SubagentName: r.SubagentName,
		SubagentTasks: []any{}, PendingSubagentInputs: []any{}, PendingSubagentApprovals: []any{},
		InputInteractions: []any{}, SkillSnapshot: skillSnapshot, PendingApprovals: []PendingApprovalDTO{},
		HasReasoning:     r.HasReasoning,
		EventSequence:    r.EventSequence,
		ExecutionEpoch:   r.ExecutionEpoch,
		ID:               r.ID,
		SessionID:        r.SessionID,
		Status:           r.Status,
		TriggerMessageID: r.TriggerMessageID,
		ReportMessageID:  r.ReportMessageID,
		ModelSnapshot:    snap,
		QueuedAt:         r.QueuedAt,
		FirstStartedAt:   r.FirstStartedAt,
		FinishedAt:       r.FinishedAt,
		CreatedAt:        r.CreatedAt,
		UpdatedAt:        r.UpdatedAt,
		SafeErrorCode:    r.SafeErrorCode,
		Usage:            usage,
	}
}

// Submit 原子提交一条用户文本任务，支持幂等重放与活跃 Run 互斥。
func (s *RunService) Submit(ctx context.Context, sessionID, userID string, in SubmitInput) (*RunDTO, error) {
	cleanText := strings.TrimSpace(in.Text)
	if cleanText == "" || strings.TrimSpace(in.RequestID) == "" {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "invalid_run_input")
	}
	fpSum := sha256.Sum256(fmt.Appendf(nil, "%s:%s", sessionID, cleanText))
	fp := hex.EncodeToString(fpSum[:])

	var out RunDTO
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		// 1. 幂等检查
		var existingReq runentity.RunRequest
		err := tx.Where("owner_id = ? AND session_id = ? AND operation = 'submit' AND request_id = ?", userID, sessionID, in.RequestID).
			First(&existingReq).Error
		if err == nil {
			if existingReq.Fingerprint != fp {
				return common.NewDomainError(http.StatusConflict, "run_conflict")
			}
			runID, _ := existingReq.Result["run_id"].(string)
			var r runentity.Run
			if err := tx.First(&r, "id = ?", runID).Error; err != nil {
				return err
			}
			out = toRunDTO(r)
			out.Replayed = true
			return nil
		} else if !errors.Is(err, gorm.ErrRecordNotFound) {
			return err
		}

		// 2. 锁定会话并检查活跃 Run 互斥
		var sess sessionentity.Session
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			Where("id = ? AND owner_id = ? AND deleted_time IS NULL", sessionID, userID).
			First(&sess).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "session_not_found")
			}
			return err
		}
		var activeCount int64
		if err := tx.Model(&runentity.Run{}).
			Where("session_id = ? AND depth = 0 AND status IN ?", sessionID, []string{StatusQueued, StatusRunning, StatusWaitingForInput, StatusWaitingForApproval, StatusWaitingForSubagents}).
			Count(&activeCount).Error; err != nil {
			return err
		}
		if activeCount > 0 {
			return common.NewDomainError(http.StatusConflict, "session_has_active_run")
		}

		// 3. 解析模型（显式指定或默认模型）并固化不含凭据的 model_snapshot_json
		var profile llmentity.LLMModelProfileVersion
		if in.ModelProfileID != nil && *in.ModelProfileID != "" {
			if err := tx.Where("id = ? AND deleted_at IS NULL AND enabled = true", *in.ModelProfileID).First(&profile).Error; err != nil {
				return common.NewDomainError(http.StatusUnprocessableEntity, "invalid_run_input")
			}
		} else {
			var def llmentity.LLMDefaultModelProfile
			if err := tx.First(&def, "singleton_id = 1").Error; err != nil {
				return common.NewDomainError(http.StatusUnprocessableEntity, "default_model_not_configured")
			}
			if err := tx.Where("id = ? AND deleted_at IS NULL AND enabled = true", def.ProfileID).First(&profile).Error; err != nil {
				return common.NewDomainError(http.StatusUnprocessableEntity, "default_model_not_configured")
			}
		}

		// 4. 读取当前系统提示词版本
		var mainPrompt, compPrompt systempromptentity.SystemPromptSetting
		if err := tx.First(&mainPrompt, "kind = 'main'").Error; err != nil {
			return common.NewDomainError(http.StatusServiceUnavailable, "system_prompt_unavailable")
		}
		if err := tx.First(&compPrompt, "kind = 'compression'").Error; err != nil {
			return common.NewDomainError(http.StatusServiceUnavailable, "system_prompt_unavailable")
		}

		var compressionPolicyID *string
		var compressionPolicy llmentity.LLMCurrentCompressionPolicy
		if err := tx.First(&compressionPolicy, "singleton_id = 1").Error; err == nil {
			compressionPolicyID = &compressionPolicy.PolicyVersionID
		} else if !errors.Is(err, gorm.ErrRecordNotFound) {
			return err
		}

		now := common.NowUTC()
		nextSeq := sess.LastMessageSequence + 1
		if err := tx.Model(&sess).Updates(map[string]any{
			"last_message_sequence": nextSeq,
			"updated_at":            now,
		}).Error; err != nil {
			return err
		}

		msgID := common.NewID("msg")
		runID := common.NewID("run")
		partsBytes, _ := json.Marshal([]map[string]any{{"type": "text", "text": cleanText}})
		userMsg := messageentity.ConversationMessage{
			ID:            msgID,
			SessionID:     sessionID,
			Role:          "user",
			Status:        "completed",
			Sequence:      nextSeq,
			Parts:         common.JSONRaw(partsBytes),
			RunID:         runID,
			ContextTurnID: common.NewID("turn"),
			CreatedAt:     now,
			CompletedAt:   &now,
			Metadata:      common.JSONMap{},
		}
		if err := tx.Create(&userMsg).Error; err != nil {
			return err
		}

		snapshot := common.JSONMap{
			"id":                           profile.ID,
			"name":                         profile.Name,
			"version":                      profile.Version,
			"scenario_label":               profile.ScenarioLabel,
			"protocol":                     profile.Protocol,
			"model":                        profile.Model,
			"context_window_tokens":        profile.ContextWindowTokens,
			"tokenizer_encoding":           profile.TokenizerEncoding,
			"supports_stream":              profile.SupportsStream,
			"supports_tools":               profile.SupportsTools,
			"supports_parallel_tool_calls": profile.SupportsParallelToolCalls,
			"max_output_tokens":            profile.MaxOutputTokens,
			"supports_vision":              profile.SupportsVision,
		}
		var defaultSkillIDs []string
		if len(in.SkillIDs) == 0 && sess.ProjectID != nil {
			var project projectentity.Project
			err := tx.Select("default_skill_ids").First(&project, "id = ? AND owner_id = ? AND deleted_time IS NULL", *sess.ProjectID, userID).Error
			if err != nil && !errors.Is(err, gorm.ErrRecordNotFound) {
				return err
			}
			_ = json.Unmarshal(project.DefaultSkillIDs, &defaultSkillIDs)
		}
		skills, err := skill.NewSkillService(tx, nil, access.NewAccessPolicyService(tx)).
			BuildSnapshot(ctx, userID, in.SkillIDs, defaultSkillIDs)
		if err != nil {
			return err
		}
		skillsJSON, err := json.Marshal(skills)
		if err != nil {
			return err
		}
		filesJSON, _ := json.Marshal(in.InputFileIDs)
		var kbRaw common.JSONRaw
		if in.HasKBOverride {
			b, _ := json.Marshal(in.KnowledgeBaseIDs)
			kbRaw = common.JSONRaw(b)
		}

		var authSessPtr *string
		if in.AuthSessionID != "" {
			authSessPtr = &in.AuthSessionID
		}

		r := runentity.Run{
			ID:                         runID,
			SessionID:                  sessionID,
			OwnerID:                    userID,
			Status:                     StatusQueued,
			TriggerMessageID:           msgID,
			ContextCutoffSequence:      nextSeq,
			ModelConfigVersionID:       profile.ID,
			ModelSnapshotJSON:          snapshot,
			MainPromptVersionID:        mainPrompt.CurrentVersionID,
			CompressionPromptVersionID: compPrompt.CurrentVersionID,
			CompressionPolicyVersionID: compressionPolicyID,
			SkillSnapshot:              common.JSONRaw(skillsJSON),
			InputFileIDs:               common.JSONRaw(filesJSON),
			KnowledgeBaseIDs:           kbRaw,
			AuthSessionID:              authSessPtr,
			QueuedAt:                   now,
			CreatedAt:                  now,
			UpdatedAt:                  now,
			Usage:                      common.JSONMap{},
		}
		if err := tx.Create(&r).Error; err != nil {
			return err
		}

		reqRecord := runentity.RunRequest{
			ID:          common.NewID("rreq"),
			OwnerID:     userID,
			SessionID:   sessionID,
			Operation:   "submit",
			RequestID:   in.RequestID,
			Fingerprint: fp,
			Result:      common.JSONMap{"run_id": r.ID},
			CreatedAt:   now,
		}
		if err := tx.Create(&reqRecord).Error; err != nil {
			return err
		}
		out = toRunDTO(r)
		return nil
	})
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// List 游标分页读取会话内 Run 列表。
func (s *RunService) List(ctx context.Context, sessionID, userID, cursor string, limit int) ([]RunDTO, *string, error) {
	if limit < 1 || limit > 100 {
		return nil, nil, common.NewDomainError(http.StatusUnprocessableEntity, "run_limit_invalid")
	}
	if _, err := s.ensureSessionOwner(ctx, s.db, sessionID, userID); err != nil {
		return nil, nil, err
	}
	query := s.db.WithContext(ctx).Model(&runentity.Run{}).
		Select("runs.*, "+hasReasoningSQL+" AS has_reasoning").
		Where("session_id = ? AND owner_id = ? AND depth = 0", sessionID, userID)
	if strings.TrimSpace(cursor) != "" {
		decoded, decodeErr := base64.RawURLEncoding.DecodeString(strings.TrimRight(cursor, "="))
		timestamp, id, _ := strings.Cut(string(decoded), "|")
		createdAt, timeErr := time.Parse(time.RFC3339Nano, timestamp)
		if decodeErr != nil || timeErr != nil || id == "" || strings.Contains(id, "|") {
			return nil, nil, common.NewDomainError(http.StatusUnprocessableEntity, "run_cursor_invalid")
		}
		query = query.Where("(created_at, id) < (?, ?)", createdAt, id)
	}
	var rows []runentity.Run
	if err := query.Order("created_at DESC, id DESC").Limit(limit + 1).Find(&rows).Error; err != nil {
		return nil, nil, err
	}
	var next *string
	if len(rows) > limit {
		rows = rows[:limit]
		last := rows[limit-1]
		cursor := base64.RawURLEncoding.EncodeToString([]byte(last.CreatedAt.UTC().Format(time.RFC3339Nano) + "|" + last.ID))
		next = &cursor
	}
	out := make([]RunDTO, 0, len(rows))
	for _, r := range rows {
		out = append(out, toRunDTO(r))
	}
	return out, next, nil
}

// Get 读取 Run 详情，并实时投影待回答输入请求与中文待审批工具卡片。
func (s *RunService) Get(ctx context.Context, sessionID, userID, runID string) (*RunDTO, error) {
	var r runentity.Run
	if err := s.db.WithContext(ctx).
		Select("runs.*, "+hasReasoningSQL+" AS has_reasoning").
		Where("id = ? AND session_id = ? AND owner_id = ?", runID, sessionID, userID).
		First(&r).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "run_not_found")
		}
		return nil, err
	}
	dto := toRunDTO(r)

	if r.Status == StatusWaitingForInput {
		var reqRow runentity.RunInputRequest
		if err := s.db.WithContext(ctx).
			Where("run_id = ? AND status = 'pending'", r.ID).
			First(&reqRow).Error; err == nil {
			dto.PendingInputRequest = &PendingInputRequestDTO{
				ID:                reqRow.ID,
				QuestionMessageID: reqRow.QuestionMessageID,
				Status:            reqRow.Status,
				CreatedAt:         reqRow.CreatedAt,
			}
		}
	}

	if r.Status == StatusWaitingForApproval {
		var calls []runentity.RunToolCall
		if err := s.db.WithContext(ctx).
			Where("run_id = ? AND status = 'pending_approval'", r.ID).
			Order("ordinal ASC").
			Find(&calls).Error; err == nil {
			for _, tc := range calls {
				args := s.loadToolCallArguments(ctx, tc.CallMessageID, tc.ToolCallID)
				var mcpTool mcpentity.MCPTool
				if tc.ToolID != nil {
					_ = s.db.WithContext(ctx).First(&mcpTool, "id = ?", *tc.ToolID).Error
				}
				if mcpTool.RemoteName == "" {
					mcpTool.RemoteName = tc.ModelName
				}
				card := tool.RenderApprovalCard(mcpTool, args)
				var sandboxProjection *sandbox.Approval
				if tc.ModelName == sandbox.ToolName {
					projection := sandbox.ProjectApproval(args, r)
					sandboxProjection = &projection
					card.DisplayName, card.Summary = "沙盒执行脚本", projection.Purpose
					card.FormattedArguments = []tool.FormattedArgument{}
				}
				if tc.ModelName == "skill_execute" {
					card.DisplayName, card.FormattedArguments = "执行技能脚本", []tool.FormattedArgument{}
					card.Summary, _ = tc.SafeSkillProjection["purpose"].(string)
				}
				dto.PendingApprovals = append(dto.PendingApprovals, PendingApprovalDTO{
					BatchMessageID: tc.CallMessageID, Ordinal: tc.Ordinal, ToolKind: tc.ToolKind,
					SafeSandboxProjection: sandboxProjection, SafeSkillProjection: tc.SafeSkillProjection,
					CallID:             tc.ID,
					ToolCallID:         tc.ToolCallID,
					ModelName:          tc.ModelName,
					DisplayName:        card.DisplayName,
					Summary:            card.Summary,
					FormattedArguments: card.FormattedArguments,
					RequestedAt:        tc.RequestedAt,
				})
			}
		}
	}
	if err := s.projectInputInteractions(ctx, r, &dto); err != nil {
		return nil, err
	}
	if r.Depth == 0 {
		if err := s.projectSubagents(ctx, r, &dto); err != nil {
			return nil, err
		}
	}
	return &dto, nil
}

func (s *RunService) loadToolCallArguments(ctx context.Context, callMessageID, toolCallID string) map[string]any {
	return loadToolCallArguments(s.db.WithContext(ctx), callMessageID, toolCallID)
}

func loadToolCallArguments(db *gorm.DB, callMessageID, toolCallID string) map[string]any {
	var msg messageentity.ExecutionMessage
	if err := db.First(&msg, "id = ?", callMessageID).Error; err != nil {
		return map[string]any{}
	}
	var parts []map[string]any
	if err := json.Unmarshal(msg.Parts, &parts); err != nil {
		return map[string]any{}
	}
	for _, p := range parts {
		if id, _ := p["tool_call_id"].(string); id == toolCallID || toolCallID == "" {
			if args, ok := p["arguments"].(map[string]any); ok {
				return args
			}
		}
	}
	return map[string]any{}
}

// Cancel 幂等取消 Run。
func (s *RunService) Cancel(ctx context.Context, sessionID, userID, runID string) (*RunDTO, error) {
	var out RunDTO
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var r runentity.Run
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			Where("id = ? AND session_id = ? AND owner_id = ?", runID, sessionID, userID).
			First(&r).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "run_not_found")
			}
			return err
		}
		if r.Status == StatusCompleted || r.Status == StatusFailed || r.Status == StatusCancelled {
			out = toRunDTO(r)
			return nil
		}
		now := common.NowUTC()
		updates := map[string]any{
			"cancel_requested_at": now,
			"updated_at":          now,
		}
		if r.Status == StatusQueued || r.Status == StatusWaitingForInput || r.Status == StatusWaitingForApproval || r.Status == StatusWaitingForSubagents {
			updates["status"] = StatusCancelled
			updates["finished_at"] = now
			r.Status = StatusCancelled
			r.FinishedAt = &now
		}
		if err := tx.Model(&r).Updates(updates).Error; err != nil {
			return err
		}
		if r.Depth == 0 {
			cancelled := tx.Model(&runentity.Run{}).
				Where("parent_run_id = ? AND status IN ?", r.ID, []string{StatusQueued, StatusWaitingForApproval, StatusWaitingForInput}).
				Updates(map[string]any{"status": StatusCancelled, "finished_at": now, "cancel_requested_at": now, "updated_at": now})
			if cancelled.Error != nil {
				return cancelled.Error
			}
			if err := tx.Model(&runentity.Run{}).Where("parent_run_id = ? AND status = ?", r.ID, StatusRunning).
				Updates(map[string]any{"cancel_requested_at": now, "updated_at": now}).Error; err != nil {
				return err
			}
		}
		out = toRunDTO(r)
		return nil
	})
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// Retry 重放对最近一次已失败主 Run 的重试请求。
func (s *RunService) Retry(ctx context.Context, sessionID, userID, runID, authSessionID, requestID string, confirmUnknown bool) (*RunDTO, error) {
	if strings.TrimSpace(requestID) == "" || len(requestID) > 128 {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "run_input_invalid")
	}
	fingerprint := sha256.Sum256([]byte(fmt.Sprintf("retry|%s|%t", runID, confirmUnknown)))
	fp := hex.EncodeToString(fingerprint[:])
	var out RunDTO
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var session sessionentity.Session
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			First(&session, "id = ? AND owner_id = ? AND deleted_time IS NULL", sessionID, userID).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "session_not_found")
			}
			return err
		}
		var request runentity.RunRequest
		err := tx.First(&request, "owner_id = ? AND session_id = ? AND operation = 'retry' AND request_id = ?", userID, sessionID, requestID).Error
		if err == nil {
			if request.Fingerprint != fp {
				return common.NewDomainError(http.StatusConflict, "run_idempotency_conflict")
			}
			var created runentity.Run
			if err := tx.Select("runs.*, "+hasReasoningSQL+" AS has_reasoning").
				First(&created, "id = ? AND session_id = ? AND owner_id = ?", request.Result["run_id"], sessionID, userID).Error; err != nil {
				return err
			}
			out = toRunDTO(created)
			out.Replayed = true
			return nil
		}
		if !errors.Is(err, gorm.ErrRecordNotFound) {
			return err
		}
		var prev runentity.Run
		if err := tx.First(&prev, "id = ? AND session_id = ? AND owner_id = ?", runID, sessionID, userID).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "run_not_found")
			}
			return err
		}
		var latest runentity.Run
		if err := tx.Select("id").Where("session_id = ? AND owner_id = ? AND depth = 0", sessionID, userID).
			Order("created_at DESC, id DESC").First(&latest).Error; err != nil && !errors.Is(err, gorm.ErrRecordNotFound) {
			return err
		}
		if latest.ID != runID {
			return common.NewDomainError(http.StatusConflict, "run_not_latest")
		}
		if prev.Status != StatusFailed {
			return common.NewDomainError(http.StatusConflict, "run_not_failed")
		}
		var active int64
		if err := tx.Model(&runentity.Run{}).Where("session_id = ? AND depth = 0 AND status IN ?", sessionID,
			[]string{StatusQueued, StatusRunning, StatusWaitingForInput, StatusWaitingForApproval, StatusWaitingForSubagents, "cancelling"}).
			Count(&active).Error; err != nil {
			return err
		}
		if active != 0 {
			return common.NewDomainError(http.StatusConflict, "session_has_active_run")
		}
		if !confirmUnknown {
			var unknown int64
			if err := tx.Model(&runentity.RunToolCall{}).Where("run_id = ? AND status = 'unknown'", runID).Count(&unknown).Error; err != nil {
				return err
			}
			if unknown > 0 {
				return common.NewDomainError(http.StatusConflict, "tool_retry_confirmation_required")
			}
		}
		var authID *string
		if authSessionID != "" {
			authID = &authSessionID
		}
		now := common.NowUTC()
		newRun := runentity.Run{
			ID:                         common.NewID("run"),
			SessionID:                  sessionID,
			OwnerID:                    userID,
			Status:                     StatusQueued,
			TriggerMessageID:           prev.TriggerMessageID,
			ContextCutoffSequence:      prev.ContextCutoffSequence,
			ModelConfigVersionID:       prev.ModelConfigVersionID,
			ModelSnapshotJSON:          prev.ModelSnapshotJSON,
			MainPromptVersionID:        prev.MainPromptVersionID,
			CompressionPromptVersionID: prev.CompressionPromptVersionID,
			CompressionPolicyVersionID: prev.CompressionPolicyVersionID,
			SkillSnapshot:              prev.SkillSnapshot,
			InputFileIDs:               prev.InputFileIDs,
			KnowledgeBaseIDs:           prev.KnowledgeBaseIDs,
			AuthSessionID:              authID,
			RetryOfRunID:               &prev.ID,
			QueuedAt:                   now,
			CreatedAt:                  now,
			UpdatedAt:                  now,
			Usage:                      common.JSONMap{},
		}
		if err := tx.Create(&newRun).Error; err != nil {
			return err
		}
		out = toRunDTO(newRun)
		return tx.Create(&runentity.RunRequest{
			ID: common.NewID("runreq"), OwnerID: userID, SessionID: sessionID, Operation: "retry",
			RequestID: requestID, Fingerprint: fp, Result: common.JSONMap{"run_id": newRun.ID}, CreatedAt: now,
		}).Error
	})
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// Answer 回答待补充输入请求并重新入队 Run。
func (s *RunService) Answer(ctx context.Context, sessionID, userID, runID, inputReqID, requestID, text string) (*RunDTO, error) {
	clean := strings.TrimSpace(text)
	if clean == "" || strings.TrimSpace(requestID) == "" || len(requestID) > 128 {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "invalid_run_input")
	}
	fpSum := sha256.Sum256([]byte(strings.Join([]string{"answer", runID, inputReqID, text}, "|")))
	fp := hex.EncodeToString(fpSum[:])
	var out RunDTO
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var r runentity.Run
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			Where("id = ? AND session_id = ? AND owner_id = ?", runID, sessionID, userID).
			First(&r).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "run_not_found")
			}
			return err
		}
		var request runentity.RunRequest
		err := tx.First(&request, "owner_id = ? AND session_id = ? AND operation = 'answer' AND request_id = ?", userID, sessionID, requestID).Error
		if err == nil {
			if request.Fingerprint != fp {
				return common.NewDomainError(http.StatusConflict, "run_idempotency_conflict")
			}
			out = toRunDTO(r)
			out.Replayed = true
			return nil
		}
		if !errors.Is(err, gorm.ErrRecordNotFound) {
			return err
		}
		if r.Status != StatusWaitingForInput {
			return common.NewDomainError(http.StatusConflict, "run_not_waiting_for_input")
		}
		var ir runentity.RunInputRequest
		if err := tx.First(&ir, "id = ? AND run_id = ? AND session_id = ?", inputReqID, r.ID, sessionID).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "input_request_not_found")
			}
			return err
		}
		if ir.Status != "pending" {
			return common.NewDomainError(http.StatusConflict, "input_request_not_pending")
		}

		now := common.NowUTC()
		var sess sessionentity.Session
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).First(&sess, "id = ? AND owner_id = ? AND deleted_time IS NULL", sessionID, userID).Error; err != nil {
			return err
		}
		nextSeq := sess.LastMessageSequence + 1
		if err := tx.Model(&sess).Updates(map[string]any{"last_message_sequence": nextSeq, "updated_at": now}).Error; err != nil {
			return err
		}
		ansMsgID := common.NewID("msg")
		partsBytes, _ := json.Marshal([]map[string]any{{"type": "text", "text": clean}})
		if err := tx.Create(&messageentity.ConversationMessage{
			ID:               ansMsgID,
			SessionID:        sessionID,
			Role:             "user",
			Status:           "completed",
			Sequence:         nextSeq,
			Parts:            common.JSONRaw(partsBytes),
			RunID:            r.ID,
			ContextTurnID:    r.TriggerMessageID,
			ReplyToMessageID: &ir.QuestionMessageID,
			CreatedAt:        now,
			CompletedAt:      &now,
			Metadata:         common.JSONMap{},
		}).Error; err != nil {
			return err
		}
		if r.Depth > 0 {
			var sequence int64
			if err := tx.Model(&messageentity.ExecutionMessage{}).Where("session_id = ?", sessionID).
				Select("COALESCE(MAX(sequence),0)").Scan(&sequence).Error; err != nil {
				return err
			}
			if err := tx.Create(&messageentity.ExecutionMessage{
				ID: common.NewID("emsg"), RunID: r.ID, SessionID: sessionID, ThreadID: r.ID, Sequence: sequence + 1,
				Role: "user", Parts: common.JSONRaw(partsBytes), SourceMessageID: &ansMsgID, CreatedAt: now, Metadata: common.JSONMap{},
			}).Error; err != nil {
				return err
			}
		}
		if err := tx.Model(&ir).Updates(map[string]any{
			"status":            "answered",
			"answer_message_id": ansMsgID,
			"answered_at":       now,
		}).Error; err != nil {
			return err
		}
		if err := tx.Model(&r).Updates(map[string]any{
			"status":                  StatusQueued,
			"context_cutoff_sequence": nextSeq,
			"queued_at":               now,
			"updated_at":              now,
		}).Error; err != nil {
			return err
		}
		r.Status, r.ContextCutoffSequence = StatusQueued, nextSeq
		out = toRunDTO(r)
		return tx.Create(&runentity.RunRequest{
			ID: common.NewID("runreq"), OwnerID: userID, SessionID: sessionID, Operation: "answer",
			RequestID: requestID, Fingerprint: fp, Result: common.JSONMap{"run_id": runID}, CreatedAt: now,
		}).Error
	})
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// DecideToolApproval 审批或拒绝工具调用；全部待审批决策完成后将 Run 重新置为 queued。
func (s *RunService) DecideToolApproval(ctx context.Context, sessionID, userID, runID, callID, requestID, decision, expectedSHA string) (*RunDTO, error) {
	if strings.TrimSpace(requestID) == "" || len(requestID) > 128 || (decision != "approve" && decision != "reject") {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "invalid_approval_decision")
	}
	fingerprint := sha256.Sum256([]byte(strings.Join([]string{runID, callID, decision, strings.ToLower(strings.TrimSpace(expectedSHA))}, "\x00")))
	fp := hex.EncodeToString(fingerprint[:])
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var r runentity.Run
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			Where("id = ? AND session_id = ? AND owner_id = ?", runID, sessionID, userID).
			First(&r).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "run_not_found")
			}
			return err
		}
		var prior runentity.RunRequest
		err := tx.First(&prior, "owner_id = ? AND session_id = ? AND operation = ? AND request_id = ?", userID, sessionID, "decide_tool_approval", requestID).Error
		switch {
		case err == nil:
			if prior.Fingerprint != fp {
				return common.NewDomainError(http.StatusConflict, "run_idempotency_conflict")
			}
			return nil
		case !errors.Is(err, gorm.ErrRecordNotFound):
			return err
		}
		if r.Status != StatusWaitingForApproval {
			return common.NewDomainError(http.StatusConflict, "run_state_invalid")
		}
		var tc runentity.RunToolCall
		if err := tx.Where("id = ? AND run_id = ?", callID, r.ID).First(&tc).Error; err != nil {
			return common.NewDomainError(http.StatusNotFound, "tool_call_not_found")
		}
		if tc.Status != "pending_approval" {
			return common.NewDomainError(http.StatusConflict, "tool_call_already_decided")
		}

		now := common.NowUTC()
		newCallStatus := "approved"
		if decision == "reject" {
			newCallStatus = "cancelled"
		}
		updates := map[string]any{
			"status":              newCallStatus,
			"approval_decision":   decision,
			"approval_decided_at": now,
		}
		if decision == "approve" && tc.ModelName == "skill_execute" && tc.SafeSkillProjection["can_approve"] != true {
			return common.NewDomainError(http.StatusConflict, "skill_execution_approval_unavailable")
		}
		if decision == "approve" && tc.ModelName == sandbox.ToolName {
			projection := sandbox.ProjectApproval(loadToolCallArguments(tx, tc.CallMessageID, tc.ToolCallID), r)
			if !projection.CanApprove || !strings.EqualFold(strings.TrimSpace(expectedSHA), projection.SHA256) {
				return common.NewDomainError(http.StatusConflict, "sandbox_approval_hash_mismatch")
			}
			updates["approved_payload_sha256"] = projection.SHA256
		}
		if err := tx.Model(&tc).Updates(updates).Error; err != nil {
			return err
		}

		var remaining int64
		if err := tx.Model(&runentity.RunToolCall{}).
			Where("run_id = ? AND status = 'pending_approval'", r.ID).
			Count(&remaining).Error; err != nil {
			return err
		}
		if remaining == 0 {
			if err := tx.Model(&r).Updates(map[string]any{
				"status":     StatusQueued,
				"queued_at":  now,
				"updated_at": now,
			}).Error; err != nil {
				return err
			}
		}
		return tx.Create(&runentity.RunRequest{
			ID: common.NewID("runreq"), OwnerID: userID, SessionID: sessionID, Operation: "decide_tool_approval",
			RequestID: requestID, Fingerprint: fp, Result: common.JSONMap{"run_id": runID, "call_id": callID}, CreatedAt: now,
		}).Error
	})
	if err != nil {
		return nil, err
	}
	return s.Get(ctx, sessionID, userID, runID)
}

// ListEvents 按 sequence 正序读取持久化 Run 事件。
func (s *RunService) ListEvents(ctx context.Context, sessionID, userID, runID string, afterSeq int64, limit int) ([]RunEventDTO, *int64, error) {
	if limit < 1 || limit > 100 || afterSeq < 0 {
		return nil, nil, common.NewDomainError(http.StatusUnprocessableEntity, "run_events_query_invalid")
	}
	if _, err := s.Get(ctx, sessionID, userID, runID); err != nil {
		return nil, nil, err
	}
	var rows []runentity.RunEvent
	if err := s.db.WithContext(ctx).
		Where("run_id = ? AND session_id = ? AND sequence > ?", runID, sessionID, afterSeq).
		Order("sequence ASC").Limit(limit + 1).Find(&rows).Error; err != nil {
		return nil, nil, err
	}
	var next *int64
	if len(rows) > limit {
		rows = rows[:limit]
		next = &rows[limit-1].Sequence
	}
	out := make([]RunEventDTO, 0, len(rows))
	for _, r := range rows {
		out = append(out, RunEventDTO{
			ID: r.ID, RunID: r.RunID, Sequence: r.Sequence,
			Type: r.Type, CreatedAt: r.CreatedAt, Payload: r.Payload,
		})
	}
	return out, next, nil
}

// ListToolCalls 列出 Run 工具调用记录。
func (s *RunService) ListToolCalls(ctx context.Context, sessionID, userID, runID string, afterOrdinal int64, limit int) ([]RunToolCallDTO, *int64, error) {
	if limit < 1 || limit > 100 || afterOrdinal < 0 {
		return nil, nil, common.NewDomainError(http.StatusUnprocessableEntity, "run_tool_calls_query_invalid")
	}
	if _, err := s.Get(ctx, sessionID, userID, runID); err != nil {
		return nil, nil, err
	}
	var rows []runentity.RunToolCall
	if err := s.db.WithContext(ctx).
		Where("run_id = ? AND session_id = ? AND ordinal > ?", runID, sessionID, afterOrdinal).
		Order("ordinal ASC").Limit(limit + 1).Find(&rows).Error; err != nil {
		return nil, nil, err
	}
	var next *int64
	if len(rows) > limit {
		rows = rows[:limit]
		next = &rows[limit-1].Ordinal
	}
	out := make([]RunToolCallDTO, 0, len(rows))
	for _, row := range rows {
		out = append(out, toToolCallDTO(row))
	}
	return out, next, nil
}

func toToolCallDTO(row runentity.RunToolCall) RunToolCallDTO {
	var duration *int64
	if row.StartedAt != nil && row.FinishedAt != nil {
		ms := max(0, row.FinishedAt.Sub(*row.StartedAt).Milliseconds())
		duration = &ms
	}
	truncated, _ := row.Outcome["truncated"].(bool)
	return RunToolCallDTO{
		ID: row.ID, ToolCallID: row.ToolCallID, Ordinal: row.Ordinal,
		ToolID: row.ToolID, ToolKind: row.ToolKind, ModelName: row.ModelName,
		DisplayName: row.ModelName, Status: row.Status, SafeErrorCode: row.SafeErrorCode,
		RoundNo: max(0, row.Round) + 1, StartedAt: row.StartedAt, FinishedAt: row.FinishedAt,
		DurationMS: duration, Truncated: truncated,
	}
}

func (s *RunService) GetToolCall(ctx context.Context, sessionID, userID, runID, callID string) (*RunToolCallDetailDTO, error) {
	var runRow runentity.Run
	if err := s.db.WithContext(ctx).First(&runRow, "id = ? AND session_id = ? AND owner_id = ?", runID, sessionID, userID).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "run_not_found")
		}
		return nil, err
	}
	var row runentity.RunToolCall
	err := s.db.WithContext(ctx).First(&row, "id = ? AND run_id = ? AND session_id = ?", callID, runID, sessionID).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, common.NewDomainError(http.StatusNotFound, "tool_call_not_found")
	}
	if err != nil {
		return nil, err
	}
	meta := mcpentity.MCPTool{RemoteName: row.ModelName}
	if row.ToolID != nil {
		err := s.db.WithContext(ctx).First(&meta, "id = ?", *row.ToolID).Error
		if err != nil && !errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, err
		}
	}
	card := tool.RenderApprovalCard(meta, s.loadToolCallArguments(ctx, row.CallMessageID, row.ToolCallID))
	detail := &RunToolCallDetailDTO{
		RunToolCallDTO: toToolCallDTO(row), BusinessSummary: card.Summary,
		FormattedArguments: card.FormattedArguments, SafeSkillProjection: row.SafeSkillProjection,
		Artifacts: []any{}, Outcome: row.Outcome,
	}
	detail.DisplayName = card.DisplayName
	if row.ModelName == "skill_execute" {
		detail.DisplayName, detail.FormattedArguments = "执行技能脚本", []tool.FormattedArgument{}
		detail.BusinessSummary, _ = row.SafeSkillProjection["purpose"].(string)
		if artifacts, ok := row.Outcome["artifacts"].([]any); ok {
			detail.Artifacts = artifacts
		}
	}
	if row.ModelName == sandbox.ToolName {
		projection := sandbox.ProjectApproval(s.loadToolCallArguments(ctx, row.CallMessageID, row.ToolCallID), runRow)
		detail.SafeSandboxProjection = &projection
		detail.DisplayName, detail.BusinessSummary = "沙盒执行脚本", projection.Purpose
		detail.FormattedArguments = []tool.FormattedArgument{}
		if artifacts, ok := row.Outcome["artifacts"].([]any); ok {
			detail.Artifacts = artifacts
		}
	}
	return detail, nil
}
