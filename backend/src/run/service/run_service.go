package service

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"
	"time"

	"athena-golang/src/common"
	"athena-golang/src/config"
	"athena-golang/src/config/typehandler"
	llmservice "athena-golang/src/llm/service"
	mcpentity "athena-golang/src/mcp/entity"
	msgentity "athena-golang/src/message/entity"
	msgrepository "athena-golang/src/message/repository"
	orgrepository "athena-golang/src/org/repository"
	runentity "athena-golang/src/run/entity"
	runrepository "athena-golang/src/run/repository"
	runmodel "athena-golang/src/run/model"
	sessrepository "athena-golang/src/session/repository"
	spservice "athena-golang/src/systemprompt/service"
	toolrt "athena-golang/src/tool/runtime"
	toolservice "athena-golang/src/tool/service"
	"athena-golang/src/web"

	"github.com/redis/go-redis/v9"
	"gorm.io/gorm"
)

// RunEventPublisher 对应 RunEventPublisher.java，持久化 run_events 并通过 Redis Pub/Sub 广播实时增量。
type RunEventPublisher struct {
	db          *gorm.DB
	runRepository   *runrepository.RunRepository
	eventRepository *runrepository.RunEventRepository
	redisClient *redis.Client
}

func NewRunEventPublisher(
	db *gorm.DB,
	runRepository *runrepository.RunRepository,
	eventRepository *runrepository.RunEventRepository,
	redisClient *redis.Client,
) *RunEventPublisher {
	return &RunEventPublisher{
		db:          db,
		runRepository:   runRepository,
		eventRepository: eventRepository,
		redisClient: redisClient,
	}
}

func RunChannelName(runID string) string {
	return "athena:run:events:" + runID
}

func (p *RunEventPublisher) Publish(ctx context.Context, runID, sessionID, eventType string, payload map[string]any) (*runentity.RunEventEntity, error) {
	if payload == nil {
		payload = map[string]any{}
	}
	var saved runentity.RunEventEntity
	err := p.db.Transaction(func(tx *gorm.DB) error {
		var seq int64
		if err := tx.Raw(
			`UPDATE runs
			 SET event_sequence = GREATEST(event_sequence, COALESCE((SELECT MAX(sequence) FROM run_events WHERE run_id = ?), 0)) + 1,
			     updated_at = ?
			 WHERE id = ?
			 RETURNING event_sequence`,
			runID, config.NowUTC(), runID,
		).Scan(&seq).Error; err != nil {
			return err
		}
		saved = runentity.RunEventEntity{
			ID:        common.NewID("revt"),
			RunID:     runID,
			SessionID: sessionID,
			Sequence:  seq,
			Type:      eventType,
			CreatedAt: config.NowUTC(),
			Payload:   typehandler.JSONMap(payload),
		}
		return p.eventRepository.WithDB(tx).Insert(&saved)
	})
	if err != nil {
		return nil, err
	}
	if p.redisClient != nil {
		dto := runmodel.RunEventResponseFromEntity(&saved)
		if raw, err := json.Marshal(dto); err == nil {
			_ = p.redisClient.Publish(ctx, RunChannelName(runID), string(raw)).Err()
		}
	}
	return &saved, nil
}

// RunReasoningService 对应 RunReasoningService.java，持久化并分页读取逐轮推理文本。
type RunReasoningService struct {
	runRepository       *runrepository.RunRepository
	reasoningRepository *runrepository.RunReasoningRepository
}

func NewRunReasoningService(runRepository *runrepository.RunRepository, reasoningRepository *runrepository.RunReasoningRepository) *RunReasoningService {
	return &RunReasoningService{runRepository: runRepository, reasoningRepository: reasoningRepository}
}

func (s *RunReasoningService) SaveRound(runID string, round int64, content string) error {
	if strings.TrimSpace(content) == "" {
		return nil
	}
	return s.reasoningRepository.UpsertRound(runID, round, content, config.NowUTC())
}

func (s *RunReasoningService) ListReasoning(sessionID, ownerID, runID string, afterRound int64) (*runmodel.ReasoningPage, error) {
	r, err := s.runRepository.SelectByIDAndSessionAndOwner(runID, sessionID, ownerID)
	if err != nil {
		return nil, err
	}
	if r == nil {
		return nil, web.ErrNotFound("run_not_found")
	}
	rows, err := s.reasoningRepository.ListAfterRound(runID, afterRound)
	if err != nil {
		return nil, err
	}
	items := make([]runmodel.ReasoningRoundItem, 0, len(rows))
	var nextAfter *int64
	for _, row := range rows {
		items = append(items, runmodel.ReasoningRoundItem{
			RoundNo: row.RoundNo,
			Text:    row.Text,
		})
		rn := row.RoundNo
		nextAfter = &rn
	}
	return &runmodel.ReasoningPage{Items: items, NextAfterRound: nextAfter}, nil
}

// RunService 对应 RunService.java，管理异步 Run 创建、查询、取消、审批与人工输入恢复。
type RunService struct {
	db                  *gorm.DB
	runRepository           *runrepository.RunRepository
	eventRepository         *runrepository.RunEventRepository
	toolCallRepository      *runrepository.RunToolCallRepository
	inputRequestRepository  *runrepository.RunInputRequestRepository
	runRequestRepository    *runrepository.RunRequestRepository
	sessionRepository       *sessrepository.SessionRepository
	convMsgRepository       *msgrepository.ConversationMessageRepository
	modelProfileService *llmservice.ModelProfileService
	systemPromptService *spservice.SystemPromptService
	eventPublisher      *RunEventPublisher
}

func NewRunService(
	db *gorm.DB,
	runRepository *runrepository.RunRepository,
	eventRepository *runrepository.RunEventRepository,
	toolCallRepository *runrepository.RunToolCallRepository,
	inputRequestRepository *runrepository.RunInputRequestRepository,
	runRequestRepository *runrepository.RunRequestRepository,
	sessionRepository *sessrepository.SessionRepository,
	convMsgRepository *msgrepository.ConversationMessageRepository,
	modelProfileService *llmservice.ModelProfileService,
	systemPromptService *spservice.SystemPromptService,
	eventPublisher *RunEventPublisher,
) *RunService {
	return &RunService{
		db:                  db,
		runRepository:           runRepository,
		eventRepository:         eventRepository,
		toolCallRepository:      toolCallRepository,
		inputRequestRepository:  inputRequestRepository,
		runRequestRepository:    runRequestRepository,
		sessionRepository:       sessionRepository,
		convMsgRepository:       convMsgRepository,
		modelProfileService: modelProfileService,
		systemPromptService: systemPromptService,
		eventPublisher:      eventPublisher,
	}
}

func (s *RunService) CreateRun(sessionID, ownerID, authSessionID, idempotencyKey string, req *runmodel.RunSubmitRequest) (*runmodel.RunResponse, error) {
	var inputText string
	if req != nil {
		inputText = strings.TrimSpace(req.Content)
		if inputText == "" {
			inputText = strings.TrimSpace(req.Text)
		}
	}
	if req == nil || (inputText == "" && len(req.Parts) == 0) {
		return nil, web.ErrUnprocessable("run_input_empty")
	}
	effKey := strings.TrimSpace(idempotencyKey)
	if effKey == "" && req.RequestID != nil {
		effKey = strings.TrimSpace(*req.RequestID)
	}
	profileID := ""
	if req.ModelProfileID != nil {
		profileID = *req.ModelProfileID
	}
	fpPayload, _ := json.Marshal(map[string]any{
		"input":              inputText,
		"parts":              req.Parts,
		"model_profile_id":   profileID,
		"input_file_ids":     req.InputFileIDs,
		"knowledge_base_ids": req.KnowledgeBaseIDs,
	})
	fp := common.SHA256HexString("create|" + sessionID + "|" + string(fpPayload))

	modelSnap, err := s.modelProfileService.BuildModelSnapshot(profileID)
	if err != nil {
		return nil, err
	}
	snapBytes, _ := json.Marshal(modelSnap)
	var snapMap map[string]any
	_ = json.Unmarshal(snapBytes, &snapMap)

	var mainPromptID *string
	if mp, err := s.systemPromptService.GetCurrentInternal("main"); err == nil && mp != nil {
		id := mp.ID
		mainPromptID = &id
	}
	var compPromptID *string
	if cp, err := s.systemPromptService.GetCurrentInternal("compression"); err == nil && cp != nil {
		id := cp.ID
		compPromptID = &id
	}
	var compPolicyID *string
	if pol, err := s.modelProfileService.GetCurrentCompressionPolicyEntity(); err == nil && pol != nil {
		id := pol.ID
		compPolicyID = &id
	}

	var created runentity.RunEntity
	var replayedID string
	var replayed bool
	err = s.db.Transaction(func(tx *gorm.DB) error {
		sm := s.sessionRepository.WithDB(tx)
		sess, err := sm.SelectActiveByIDAndOwnerForUpdate(sessionID, ownerID)
		if err != nil {
			return err
		}
		if sess == nil {
			return web.ErrNotFound("session_not_found")
		}
		if effKey != "" && s.runRequestRepository != nil {
			if ex, err := s.runRequestRepository.WithDB(tx).FindByIdempotency(sessionID, ownerID, "submit", effKey); err == nil && ex != nil {
				if ex.Fingerprint != fp {
					return web.ErrConflict("idempotency_conflict")
				}
				var res struct {
					RunID string `json:"run_id"`
				}
				_ = json.Unmarshal([]byte(ex.Result), &res)
				replayedID = res.RunID
				replayed = true
				return nil
			}
		}
		activeRuns, err := sm.CountActiveRuns(sessionID)
		if err != nil {
			return err
		}
		if activeRuns > 0 {
			return web.ErrConflict("session_has_active_run")
		}

		now := config.NowUTC()
		seq, err := sm.IncrementSequence(sessionID, 1, now)
		if err != nil {
			return err
		}
		runID := common.NewID("run")
		userMsgID := common.NewID("cmsg")
		turnID := common.NewID("turn")
		parts := req.Parts
		if len(parts) == 0 {
			parts = []any{map[string]any{"type": "text", "text": inputText}}
		}
		clientMsgID := req.ClientMessageID
		if clientMsgID == nil && req.RequestID != nil {
			clientMsgID = req.RequestID
		}
		if err := s.convMsgRepository.WithDB(tx).Insert(&msgentity.ConversationMessageEntity{
			ID:              userMsgID,
			SessionID:       sessionID,
			Role:            "user",
			Status:          "completed",
			Sequence:        seq,
			Parts:           typehandler.JSONList(parts),
			RunID:           &runID,
			ContextTurnID:   &turnID,
			ClientMessageID: clientMsgID,
			CreatedAt:       now,
			CompletedAt:     &now,
			Metadata:        typehandler.JSONMap{},
		}); err != nil {
			return err
		}

		mcvID := modelSnap.ID
		asID := authSessionID
		created = runentity.RunEntity{
			ID:                         runID,
			SessionID:                  sessionID,
			OwnerID:                    ownerID,
			Status:                     "queued",
			TriggerMessageID:           &userMsgID,
			ContextCutoffSequence:      &seq,
			ModelConfigVersionID:       &mcvID,
			ModelSnapshotJSON:          typehandler.JSONMap(snapMap),
			MainPromptVersionID:        mainPromptID,
			CompressionPromptVersionID: compPromptID,
			CompressionPolicyVersionID: compPolicyID,
			InputFileIDs:               typehandler.StringList(req.InputFileIDs),
			KnowledgeBaseIDs:           typehandler.StringList(req.KnowledgeBaseIDs),
			AuthSessionID:              &asID,
			Usage:                      typehandler.JSONMap{},
			QueuedAt:                   &now,
			CreatedAt:                  now,
			UpdatedAt:                  now,
			RootRunID:                  &runID,
			Depth:                      0,
		}
		if err := s.runRepository.WithDB(tx).Insert(&created); err != nil {
			return err
		}
		if effKey != "" && s.runRequestRepository != nil {
			resBytes, _ := json.Marshal(map[string]string{"run_id": runID})
			_ = s.runRequestRepository.WithDB(tx).Insert(&runentity.RunRequestEntity{
				ID:          common.NewID("rreq"),
				SessionID:   sessionID,
				OwnerID:     ownerID,
				Operation:   "submit",
				RequestID:   effKey,
				Fingerprint: fp,
				Result:      string(resBytes),
				CreatedAt:   now,
			})
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	if replayed {
		row, err := s.runRepository.SelectByIDAndSessionAndOwner(replayedID, sessionID, ownerID)
		if err != nil {
			return nil, err
		}
		if row != nil {
			resp := runmodel.RunResponseFromEntity(row)
			resp.Replayed = true
			s.populatePendingApprovals(&resp, ownerID)
			return &resp, nil
		}
	}
	resp := runmodel.RunResponseFromEntity(&created)
	return &resp, nil
}

func (s *RunService) ListRuns(sessionID, ownerID string, limit int) (*runmodel.RunListResponse, error) {
	if limit < 1 || limit > 100 {
		limit = 20
	}
	rows, err := s.runRepository.ListBySession(sessionID, ownerID, limit+1)
	if err != nil {
		return nil, err
	}
	hasMore := len(rows) > limit
	if hasMore {
		rows = rows[:limit]
	}
	items := make([]runmodel.RunResponse, 0, len(rows))
	for i := range rows {
		r := runmodel.RunResponseFromEntity(&rows[i])
		s.populatePendingApprovals(&r)
		items = append(items, r)
	}
	var nextCursor *string
	if hasMore && len(items) > 0 {
		id := items[len(items)-1].ID
		nextCursor = &id
	}
	return &runmodel.RunListResponse{Items: items, NextCursor: nextCursor}, nil
}

func (s *RunService) GetRun(sessionID, ownerID, runID string) (*runmodel.RunResponse, error) {
	r, err := s.runRepository.SelectByIDAndSessionAndOwner(runID, sessionID, ownerID)
	if err != nil {
		return nil, err
	}
	if r == nil {
		return nil, web.ErrNotFound("run_not_found")
	}
	resp := runmodel.RunResponseFromEntity(r)
	s.populatePendingApprovals(&resp)
	return &resp, nil
}

func (s *RunService) RetryRun(ctx context.Context, sessionID, ownerID, runID, authSessionID string, req *runmodel.RunRetryRequest) (*runmodel.RunResponse, error) {
	reqID := ""
	if req != nil && req.RequestID != nil {
		reqID = strings.TrimSpace(*req.RequestID)
	}
	if reqID == "" || len([]rune(reqID)) > 128 {
		return nil, web.ErrUnprocessable("run_input_invalid")
	}
	confirmUnknown := req != nil && req.ConfirmUnknown
	fp := common.SHA256HexString("retry|" + runID + "|" + fmt.Sprintf("%v", confirmUnknown))

	var createdID string
	var replayed bool
	err := s.db.Transaction(func(tx *gorm.DB) error {
		sm := s.sessionRepository.WithDB(tx)
		sess, err := sm.SelectActiveByIDAndOwnerForUpdate(sessionID, ownerID)
		if err != nil {
			return err
		}
		if sess == nil {
			return web.ErrNotFound("session_not_found")
		}
		if ex, err := s.runRequestRepository.WithDB(tx).FindByIdempotency(sessionID, ownerID, "retry", reqID); err == nil && ex != nil {
			if ex.Fingerprint != fp {
				return web.ErrConflict("idempotency_conflict")
			}
			var res struct {
				RunID string `json:"run_id"`
			}
			_ = json.Unmarshal([]byte(ex.Result), &res)
			createdID = res.RunID
			replayed = true
			return nil
		}

		rm := s.runRepository.WithDB(tx)
		source, err := rm.SelectByIDAndSessionAndOwnerForUpdate(runID, sessionID, ownerID)
		if err != nil {
			return err
		}
		if source == nil {
			return web.ErrNotFound("run_not_found")
		}
		latest, err := rm.SelectLatestMainRun(sessionID, ownerID)
		if err != nil {
			return err
		}
		if latest == nil || latest.ID != runID {
			return web.ErrConflict("run_not_latest")
		}
		if source.Status != "failed" && source.Status != "cancelled" {
			return web.ErrConflict("run_not_failed")
		}
		activeRuns, err := sm.CountActiveRuns(sessionID)
		if err != nil {
			return err
		}
		if activeRuns > 0 {
			return web.ErrConflict("session_has_active_run")
		}
		if !confirmUnknown {
			unknowns, err := s.toolCallRepository.WithDB(tx).CountUnknownCalls(runID)
			if err != nil {
				return err
			}
			if unknowns > 0 {
				return web.ErrConflict("tool_retry_confirmation_required")
			}
		}

		profileID := ""
		if req != nil && req.ModelProfileID != nil && strings.TrimSpace(*req.ModelProfileID) != "" {
			profileID = strings.TrimSpace(*req.ModelProfileID)
		} else if source.ModelConfigVersionID != nil {
			profileID = *source.ModelConfigVersionID
		}
		modelSnap, err := s.modelProfileService.BuildModelSnapshot(profileID)
		if err != nil {
			return err
		}
		snapBytes, _ := json.Marshal(modelSnap)
		var snapMap map[string]any
		_ = json.Unmarshal(snapBytes, &snapMap)

		now := config.NowUTC()
		newRunID := common.NewID("run")
		mcvID := modelSnap.ID
		asID := authSessionID
		newRun := runentity.RunEntity{
			ID:                         newRunID,
			SessionID:                  sessionID,
			OwnerID:                    ownerID,
			Status:                     "queued",
			TriggerMessageID:           source.TriggerMessageID,
			ContextCutoffSequence:      source.ContextCutoffSequence,
			RetryOfRunID:               &source.ID,
			ModelConfigVersionID:       &mcvID,
			ModelSnapshotJSON:          typehandler.JSONMap(snapMap),
			MainPromptVersionID:        source.MainPromptVersionID,
			CompressionPromptVersionID: source.CompressionPromptVersionID,
			CompressionPolicyVersionID: source.CompressionPolicyVersionID,
			SkillSnapshot:              source.SkillSnapshot,
			InputFileIDs:               source.InputFileIDs,
			KnowledgeBaseIDs:           source.KnowledgeBaseIDs,
			AuthSessionID:              &asID,
			Usage:                      typehandler.JSONMap{},
			QueuedAt:                   &now,
			CreatedAt:                  now,
			UpdatedAt:                  now,
			RootRunID:                  &newRunID,
			Depth:                      0,
		}
		if err := rm.Insert(&newRun); err != nil {
			return err
		}
		resBytes, _ := json.Marshal(map[string]string{"run_id": newRunID})
		_ = s.runRequestRepository.WithDB(tx).Insert(&runentity.RunRequestEntity{
			ID:          common.NewID("rreq"),
			SessionID:   sessionID,
			OwnerID:     ownerID,
			Operation:   "retry",
			RequestID:   reqID,
			Fingerprint: fp,
			Result:      string(resBytes),
			CreatedAt:   now,
		})
		createdID = newRunID
		return nil
	})
	if err != nil {
		return nil, err
	}
	if !replayed {
		_, _ = s.eventPublisher.Publish(ctx, createdID, sessionID, "run_queued", map[string]any{"run_id": createdID, "status": "queued"})
	}
	row, err := s.runRepository.SelectByIDAndSessionAndOwner(createdID, sessionID, ownerID)
	if err != nil {
		return nil, err
	}
	resp := runmodel.RunResponseFromEntity(row)
	resp.Replayed = replayed
	s.populatePendingApprovals(&resp)
	return &resp, nil
}

func (s *RunService) ListEvents(sessionID, ownerID, runID string, afterSeq int64, limit int) (*runmodel.RunEventListResponse, error) {
	if _, err := s.GetRun(sessionID, ownerID, runID); err != nil {
		return nil, err
	}
	if limit < 1 || limit > 500 {
		limit = 100
	}
	rows, err := s.eventRepository.ListAfterSequence(runID, afterSeq, limit)
	if err != nil {
		return nil, err
	}
	items := make([]runmodel.RunEventResponse, 0, len(rows))
	for i := range rows {
		items = append(items, runmodel.RunEventResponseFromEntity(&rows[i]))
	}
	return &runmodel.RunEventListResponse{Items: items}, nil
}

func (s *RunService) ListToolCalls(sessionID, ownerID, runID string) (*runmodel.RunToolCallListResponse, error) {
	if _, err := s.GetRun(sessionID, ownerID, runID); err != nil {
		return nil, err
	}
	rows, err := s.toolCallRepository.ListByRunID(runID)
	if err != nil {
		return nil, err
	}
	items := make([]runmodel.RunToolCallResponse, 0, len(rows))
	for i := range rows {
		items = append(items, runmodel.RunToolCallResponseFromEntity(&rows[i]))
	}
	return &runmodel.RunToolCallListResponse{Items: items}, nil
}

func (s *RunService) GetToolCall(sessionID, ownerID, runID, callID string) (*runmodel.RunToolCallResponse, error) {
	if _, err := s.GetRun(sessionID, ownerID, runID); err != nil {
		return nil, err
	}
	tc, err := s.toolCallRepository.SelectByIDAndRun(callID, runID)
	if err != nil {
		return nil, err
	}
	if tc == nil {
		return nil, web.ErrNotFound("tool_call_not_found")
	}
	resp := runmodel.RunToolCallResponseFromEntity(tc)
	mcpMeta := s.loadMcpToolMeta(tc.ToolID)
	if mcpMeta != nil && mcpMeta.DisplayName != nil && strings.TrimSpace(*mcpMeta.DisplayName) != "" {
		dn := toolservice.SanitizeDisplayText(*mcpMeta.DisplayName, 120)
		resp.DisplayName = &dn
	}
	if tc.CallMessageID != nil {
		argsMap := s.loadToolCallArgs(*tc.CallMessageID, tc.ToolCallID)
		var paramLabels map[string]any
		if mcpMeta != nil {
			argsMap = s.applyIdentityDisplay(ownerID, map[string]any(mcpMeta.InputSchemaJSON), argsMap)
			paramLabels = map[string]any(mcpMeta.ParameterLabelsJSON)
		}
		projected, hidden := toolservice.ProjectWhitelistedArguments(argsMap, paramLabels)
		for _, item := range projected {
			resp.FormattedArguments = append(resp.FormattedArguments, runmodel.FormattedToolArgumentResponse{
				Key:   item.Key,
				Label: item.Label,
				Value: item.Value,
			})
		}
		resp.HiddenArgumentCount = hidden
	}
	return &resp, nil
}

func (s *RunService) CancelRun(ctx context.Context, sessionID, ownerID, runID string) (*runmodel.RunResponse, error) {
	var updated runentity.RunEntity
	err := s.db.Transaction(func(tx *gorm.DB) error {
		rm := s.runRepository.WithDB(tx)
		r, err := rm.SelectByIDForUpdate(runID)
		if err != nil {
			return err
		}
		if r == nil || r.SessionID != sessionID || r.OwnerID != ownerID {
			return web.ErrNotFound("run_not_found")
		}
		now := config.NowUTC()
		r.CancelRequestedAt = &now
		if r.Status == "queued" || r.Status == "waiting_for_approval" || r.Status == "waiting_for_input" || r.Status == "waiting_for_subagents" {
			r.Status = "cancelled"
			r.FinishedAt = &now
		}
		r.UpdatedAt = now
		if err := rm.UpdateByID(r); err != nil {
			return err
		}
		if children, cerr := rm.ListChildrenByParentRunIDForUpdate(runID); cerr == nil {
			for i := range children {
				ch := &children[i]
				if ch.Status == "queued" || ch.Status == "running" || ch.Status == "waiting_for_approval" || ch.Status == "waiting_for_input" {
					ch.CancelRequestedAt = &now
					if ch.Status != "running" {
						ch.Status = "cancelled"
						ch.FinishedAt = &now
					}
					ch.UpdatedAt = now
					_ = rm.UpdateByID(ch)
				}
			}
		}
		updated = *r
		return nil
	})
	if err != nil {
		return nil, err
	}
	_, _ = s.eventPublisher.Publish(ctx, runID, sessionID, "cancel_requested", map[string]any{"status": updated.Status})
	resp := runmodel.RunResponseFromEntity(&updated)
	s.populatePendingApprovals(&resp)
	return &resp, nil
}

func (s *RunService) DecideToolApproval(ctx context.Context, sessionID, ownerID, runID, callID string, req *runmodel.RunToolApprovalRequest) (*runmodel.RunResponse, error) {
	if req == nil {
		return nil, web.ErrUnprocessable("approval_decision_invalid")
	}
	var dbDecision, tcStatus string
	switch req.Decision {
	case "approve", "approved":
		dbDecision = "approve"
		tcStatus = "approved"
	case "reject", "rejected":
		dbDecision = "reject"
		tcStatus = "cancelled"
	default:
		return nil, web.ErrUnprocessable("approval_decision_invalid")
	}
	var updated runentity.RunEntity
	err := s.db.Transaction(func(tx *gorm.DB) error {
		rm := s.runRepository.WithDB(tx)
		tcm := s.toolCallRepository.WithDB(tx)
		r, err := rm.SelectByIDForUpdate(runID)
		if err != nil {
			return err
		}
		if r == nil || r.SessionID != sessionID || r.OwnerID != ownerID {
			return web.ErrNotFound("run_not_found")
		}
		tc, err := tcm.SelectByIDAndRun(callID, runID)
		if err != nil {
			return err
		}
		if tc == nil {
			return web.ErrNotFound("tool_call_not_found")
		}
		if req.ExpectedScriptSHA256 != nil && tc.ApprovedPayloadSHA256 != nil && *req.ExpectedScriptSHA256 != "" && *req.ExpectedScriptSHA256 != *tc.ApprovedPayloadSHA256 {
			return web.ErrConflict("approval_payload_mismatch")
		}
		now := config.NowUTC()
		tc.ApprovalDecision = &dbDecision
		tc.ApprovalDecidedAt = &now
		tc.Status = tcStatus
		if err := tcm.UpdateByID(tc); err != nil {
			return err
		}
		if r.Status == "waiting_for_approval" {
			r.Status = "queued"
			r.QueuedAt = &now
			r.UpdatedAt = now
			if err := rm.UpdateByID(r); err != nil {
				return err
			}
		}
		updated = *r
		return nil
	})
	if err != nil {
		return nil, err
	}
	_, _ = s.eventPublisher.Publish(ctx, runID, sessionID, "approval_resumed", map[string]any{"tool_call_id": callID, "decision": dbDecision})
	resp := runmodel.RunResponseFromEntity(&updated)
	s.populatePendingApprovals(&resp)
	return &resp, nil
}

func (s *RunService) AnswerInputRequest(ctx context.Context, sessionID, ownerID, runID string, req *runmodel.RunAnswerRequest) (*runmodel.RunResponse, error) {
	if req == nil || strings.TrimSpace(req.Answer) == "" {
		return nil, web.ErrUnprocessable("run_answer_empty")
	}
	var updated runentity.RunEntity
	err := s.db.Transaction(func(tx *gorm.DB) error {
		rm := s.runRepository.WithDB(tx)
		irm := s.inputRequestRepository.WithDB(tx)
		r, err := rm.SelectByIDForUpdate(runID)
		if err != nil {
			return err
		}
		if r == nil || r.SessionID != sessionID || r.OwnerID != ownerID {
			return web.ErrNotFound("run_not_found")
		}
		ir, err := irm.SelectPendingByRunID(runID)
		if err != nil {
			return err
		}
		if ir == nil {
			return web.ErrConflict("no_pending_input_request")
		}
		now := config.NowUTC()
		ans := req.Answer
		ir.AnswerText = &ans
		ir.Status = "answered"
		ir.AnsweredAt = &now
		if err := irm.UpdateByID(ir); err != nil {
			return err
		}
		r.Status = "queued"
		r.QueuedAt = &now
		r.UpdatedAt = now
		if err := rm.UpdateByID(r); err != nil {
			return err
		}
		updated = *r
		return nil
	})
	if err != nil {
		return nil, err
	}
	_, _ = s.eventPublisher.Publish(ctx, runID, sessionID, "input_request_answered", map[string]any{"run_id": runID, "status": updated.Status})
	resp := runmodel.RunResponseFromEntity(&updated)
	s.populatePendingApprovals(&resp)
	return &resp, nil
}

// RunStreamService 对应 RunStreamService.java，基于数据库历史回放 + Redis Pub/Sub 提供 SSE 实时事件流。
type RunStreamService struct {
	runService  *RunService
	redisClient *redis.Client
}

func NewRunStreamService(runService *RunService, redisClient *redis.Client) *RunStreamService {
	return &RunStreamService{runService: runService, redisClient: redisClient}
}

func (s *RunService) populatePendingApprovals(resp *runmodel.RunResponse, ownerID ...string) {
	if resp == nil {
		return
	}
	effOwner := ""
	if len(ownerID) > 0 {
		effOwner = ownerID[0]
	}
	if resp.Status == "waiting_for_input" && s.inputRequestRepository != nil {
		if ir, err := s.inputRequestRepository.SelectPendingByRunID(resp.ID); err == nil && ir != nil {
			resp.PendingInput = map[string]any{
				"input_request_id": ir.ID,
				"question":         ir.Prompt,
				"prompt":           ir.Prompt,
				"schema":           map[string]any(ir.SchemaJSON),
				"status":           ir.Status,
				"created_at":       ir.CreatedAt,
			}
		}
	}
	if resp.ParentRunID == nil {
		if children, err := s.runRepository.ListChildrenByParentRunID(resp.ID); err == nil && len(children) > 0 {
			tasks := make([]any, 0, len(children))
			for _, ch := range children {
				tasks = append(tasks, map[string]any{
					"run_id":              ch.ID,
					"parent_tool_call_id": ch.ParentToolCallID,
					"subagent_profile_id": ch.SubagentProfileID,
					"subagent_slug":       ch.SubagentSlug,
					"subagent_name":       ch.SubagentName,
					"status":              ch.Status,
					"safe_error_code":     ch.SafeErrorCode,
					"created_at":          ch.CreatedAt,
					"finished_at":         ch.FinishedAt,
				})
				if ch.Status == "waiting_for_approval" {
					childResp := runmodel.RunResponseFromEntity(&ch)
					s.populatePendingApprovals(&childResp, ch.OwnerID)
					for _, pa := range childResp.PendingApprovals {
						resp.PendingSubagentApprovals = append(resp.PendingSubagentApprovals, map[string]any{
							"subagent_run_id": ch.ID,
							"subagent_slug":   ch.SubagentSlug,
							"subagent_name":   ch.SubagentName,
							"approval":        pa,
						})
					}
				}
				if ch.Status == "waiting_for_input" && s.inputRequestRepository != nil {
					if ir, err := s.inputRequestRepository.SelectPendingByRunID(ch.ID); err == nil && ir != nil {
						resp.PendingSubagentInputs = append(resp.PendingSubagentInputs, map[string]any{
							"subagent_run_id":  ch.ID,
							"subagent_slug":    ch.SubagentSlug,
							"subagent_name":    ch.SubagentName,
							"input_request_id": ir.ID,
							"prompt":           ir.Prompt,
							"schema":           map[string]any(ir.SchemaJSON),
							"status":           ir.Status,
							"created_at":       ir.CreatedAt,
						})
					}
				}
			}
			resp.SubagentTasks = tasks
		}
	}
	if resp.Status != "waiting_for_approval" {
		return
	}
	if effOwner == "" && s.runRepository != nil {
		if r, err := s.runRepository.SelectByID(resp.ID); err == nil && r != nil {
			effOwner = r.OwnerID
		}
	}
	rows, err := s.toolCallRepository.ListByRunID(resp.ID)
	if err != nil {
		return
	}
	for _, tc := range rows {
		if tc.Status != "pending_approval" {
			continue
		}
		batchMsgID := ""
		if tc.CallMessageID != nil {
			batchMsgID = *tc.CallMessageID
		}
		argsMap := s.loadToolCallArgs(batchMsgID, tc.ToolCallID)
		mcpMeta := s.loadMcpToolMeta(tc.ToolID)
		var paramLabels map[string]any
		var displayNamePtr *string
		var approvalTemplate string
		fallbackName := tc.ModelName
		if mcpMeta != nil {
			argsMap = s.applyIdentityDisplay(effOwner, map[string]any(mcpMeta.InputSchemaJSON), argsMap)
			paramLabels = map[string]any(mcpMeta.ParameterLabelsJSON)
			if mcpMeta.DisplayName != nil && strings.TrimSpace(*mcpMeta.DisplayName) != "" {
				dn := toolservice.SanitizeDisplayText(*mcpMeta.DisplayName, 120)
				displayNamePtr = &dn
				fallbackName = dn
			}
			if mcpMeta.ApprovalSummaryTemplate != nil {
				approvalTemplate = *mcpMeta.ApprovalSummaryTemplate
			}
		}
		projected, hiddenCount := toolservice.ProjectWhitelistedArguments(argsMap, paramLabels)
		formatted := make([]runmodel.FormattedToolArgumentResponse, 0, len(projected))
		for _, item := range projected {
			formatted = append(formatted, runmodel.FormattedToolArgumentResponse{
				Key:   item.Key,
				Label: item.Label,
				Value: item.Value,
			})
		}
		summary := toolservice.FormatApprovalSummary(approvalTemplate, fallbackName, argsMap)
		kind := tc.ToolKind
		var sandboxProj *runmodel.SafeSandboxApprovalProjectionResponse
		if tc.ModelName == "sandbox_execute" {
			rt, _ := argsMap["runtime"].(string)
			if rt == "" {
				rt = "python"
			}
			script, _ := argsMap["script"].(string)
			sha := ""
			if tc.ApprovedPayloadSHA256 != nil {
				sha = *tc.ApprovedPayloadSHA256
			} else {
				sha = common.SHA256HexString(script)
			}
			lineCount := 0
			if script != "" {
				lineCount = len(strings.Split(script, "\n"))
			}
			sandboxProj = &runmodel.SafeSandboxApprovalProjectionResponse{
				Runtime:      rt,
				Script:       script,
				ScriptSHA256: sha,
				LineCount:    lineCount,
				CharCount:    len([]rune(script)),
				InputFileIDs: []string{},
				CanApprove:   true,
			}
		}
		var skillProj map[string]any
		if len(tc.SafeSkillProjection) > 0 {
			skillProj = map[string]any(tc.SafeSkillProjection)
		}
		resp.PendingApprovals = append(resp.PendingApprovals, runmodel.RunPendingToolApprovalResponse{
			CallID:                tc.ID,
			BatchMessageID:        batchMsgID,
			ModelName:             tc.ModelName,
			DisplayName:           displayNamePtr,
			ToolKind:              &kind,
			Ordinal:               tc.Ordinal,
			RequestedAt:           tc.RequestedAt,
			ApprovalSummary:       &summary,
			FormattedArguments:    formatted,
			HiddenArgumentCount:   hiddenCount,
			SafeSkillProjection:   skillProj,
			SafeSandboxProjection: sandboxProj,
		})
	}
}

func (s *RunService) applyIdentityDisplay(ownerID string, schemaMap map[string]any, args map[string]any) map[string]any {
	if s.db == nil || strings.TrimSpace(ownerID) == "" {
		return args
	}
	return toolrt.ApplyMcpIdentityForDisplay(config.LoadFromEnv(), orgrepository.NewUserRepository(s.db), ownerID, schemaMap, args)
}

func (s *RunService) loadMcpToolMeta(toolID string) *mcpentity.McpToolEntity {
	if s.db == nil || strings.TrimSpace(toolID) == "" || strings.HasPrefix(toolID, "builtin_") {
		return nil
	}
	var t mcpentity.McpToolEntity
	if err := s.db.Where("id = ?", toolID).First(&t).Error; err != nil {
		return nil
	}
	return &t
}

func (s *RunService) loadToolCallArgs(callMessageID, toolCallID string) map[string]any {
	out := map[string]any{}
	if callMessageID == "" {
		return out
	}
	var msg msgentity.ExecutionMessageEntity
	if err := s.db.Where("id = ?", callMessageID).First(&msg).Error; err != nil {
		return out
	}
	for _, rawPart := range msg.Parts {
		pm, ok := rawPart.(map[string]any)
		if !ok {
			continue
		}
		if pm["type"] == "tool_call" && pm["tool_call_id"] == toolCallID {
			if args, ok := pm["arguments"].(map[string]any); ok {
				return args
			}
			if argStr, ok := pm["arguments"].(string); ok {
				_ = json.Unmarshal([]byte(argStr), &out)
				return out
			}
		}
	}
	return out
}

func (s *RunStreamService) StreamEvents(
	ctx context.Context,
	sessionID, ownerID, runID string,
	afterSeq int64,
	emit func(eventID string, eventType string, data []byte) error,
) error {
	runResp, err := s.runService.GetRun(sessionID, ownerID, runID)
	if err != nil {
		return err
	}
	emitSnapshot := func(r *runmodel.RunResponse) error {
		env := map[string]any{
			"run_id":          r.ID,
			"execution_epoch": r.ExecutionEpoch,
			"payload":         r,
		}
		raw, _ := json.Marshal(env)
		return emit("", "snapshot", raw)
	}
	emitWireEvent := func(ev runmodel.RunEventResponse, epoch int64) error {
		switch ev.Type {
		case "reasoning_delta":
			env := map[string]any{
				"run_id":          ev.RunID,
				"execution_epoch": epoch,
				"payload":         ev.Payload,
			}
			raw, _ := json.Marshal(env)
			return emit(fmt.Sprintf("%d", ev.Sequence), "reasoning_delta", raw)
		case "text_delta":
			env := map[string]any{
				"run_id":          ev.RunID,
				"execution_epoch": epoch,
				"payload":         ev.Payload,
			}
			raw, _ := json.Marshal(env)
			return emit(fmt.Sprintf("%d", ev.Sequence), "text_delta", raw)
		default:
			env := map[string]any{
				"run_id":          ev.RunID,
				"execution_epoch": epoch,
				"payload":         map[string]any{"event": ev},
			}
			raw, _ := json.Marshal(env)
			return emit(fmt.Sprintf("%d", ev.Sequence), "run_event", raw)
		}
	}

	if err := emitSnapshot(runResp); err != nil {
		return err
	}

	var pubsub *redis.PubSub
	if s.redisClient != nil {
		pubsub = s.redisClient.Subscribe(ctx, RunChannelName(runID))
		defer pubsub.Close()
	}

	lastSeq := afterSeq
	hist, err := s.runService.ListEvents(sessionID, ownerID, runID, lastSeq, 500)
	if err != nil {
		return err
	}
	for _, ev := range hist.Items {
		if err := emitWireEvent(ev, runResp.ExecutionEpoch); err != nil {
			return err
		}
		lastSeq = ev.Sequence
	}
	if isTerminalStatus(runResp.Status) {
		return nil
	}

	var ch <-chan *redis.Message
	if pubsub != nil {
		ch = pubsub.Channel()
	}
	ticker := time.NewTicker(1 * time.Second)
	defer ticker.Stop()

	for {
		select {
		case <-ctx.Done():
			return nil
		case msg, ok := <-ch:
			if !ok {
				return nil
			}
			var ev runmodel.RunEventResponse
			if err := json.Unmarshal([]byte(msg.Payload), &ev); err != nil {
				continue
			}
			if ev.Sequence <= lastSeq {
				continue
			}
			if err := emitWireEvent(ev, runResp.ExecutionEpoch); err != nil {
				return err
			}
			lastSeq = ev.Sequence
			if ev.Type == "completed" || ev.Type == "failed" || ev.Type == "cancelled" || ev.Type == "waiting_for_approval" || ev.Type == "waiting_for_input" {
				if cur, err := s.runService.GetRun(sessionID, ownerID, runID); err == nil {
					_ = emitSnapshot(cur)
					if isTerminalStatus(cur.Status) {
						return nil
					}
				}
			}
		case <-ticker.C:
			more, err := s.runService.ListEvents(sessionID, ownerID, runID, lastSeq, 200)
			if err == nil {
				for _, ev := range more.Items {
					if err := emitWireEvent(ev, runResp.ExecutionEpoch); err != nil {
						return err
					}
					lastSeq = ev.Sequence
				}
			}
			cur, err := s.runService.GetRun(sessionID, ownerID, runID)
			if err != nil {
				return nil
			}
			runResp = cur
			if isTerminalStatus(cur.Status) {
				_ = emitSnapshot(cur)
				return nil
			}
		}
	}
}

func isTerminalStatus(status string) bool {
	return status == "completed" || status == "failed" || status == "cancelled"
}
