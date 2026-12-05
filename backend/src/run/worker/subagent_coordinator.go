package worker

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"

	"athena-golang/src/common"
	"athena-golang/src/config"
	"athena-golang/src/config/typehandler"
	llmservice "athena-golang/src/llm/service"
	msgservice "athena-golang/src/message/service"
	runentity "athena-golang/src/run/entity"
	runrepository "athena-golang/src/run/repository"
	runservice "athena-golang/src/run/service"
	subentity "athena-golang/src/subagent/entity"
	subservice "athena-golang/src/subagent/service"

	"gorm.io/gorm"
)

const (
	maxSubagentDispatchesPerRound = 8
	maxSubagentDispatchesPerRun   = 20
)

type SubagentDispatchTask struct {
	SubagentSlug string `json:"subagent_slug"`
	Task         string `json:"task"`
}

// SubagentRunCoordinator 对应 SubagentRunCoordinator.java，负责异步子代理派发、父 Run 挂起与终态唤醒。
type SubagentRunCoordinator struct {
	db                  *gorm.DB
	runRepository           *runrepository.RunRepository
	toolCallRepository      *runrepository.RunToolCallRepository
	execMsgWriter       *msgservice.ExecutionMessageWriter
	subagentService     *subservice.SubagentService
	modelProfileService *llmservice.ModelProfileService
	eventPublisher      *runservice.RunEventPublisher
}

func NewSubagentRunCoordinator(
	db *gorm.DB,
	runRepository *runrepository.RunRepository,
	toolCallRepository *runrepository.RunToolCallRepository,
	execMsgWriter *msgservice.ExecutionMessageWriter,
	subagentService *subservice.SubagentService,
	modelProfileService *llmservice.ModelProfileService,
	eventPublisher *runservice.RunEventPublisher,
) *SubagentRunCoordinator {
	return &SubagentRunCoordinator{
		db:                  db,
		runRepository:           runRepository,
		toolCallRepository:      toolCallRepository,
		execMsgWriter:       execMsgWriter,
		subagentService:     subagentService,
		modelProfileService: modelProfileService,
		eventPublisher:      eventPublisher,
	}
}

func (c *SubagentRunCoordinator) DispatchAndSuspendParent(
	ctx context.Context,
	parentRun *runentity.RunEntity,
	tcRecord *runentity.RunToolCallEntity,
	args map[string]any,
) (bool, string) {
	if parentRun.ParentRunID != nil {
		return false, `{"error":"nested_subagent_forbidden"}`
	}
	rawTasks, _ := args["tasks"].([]any)
	if len(rawTasks) == 0 {
		return false, `{"error":"subagent_tasks_empty"}`
	}
	if len(rawTasks) > maxSubagentDispatchesPerRound {
		return false, fmt.Sprintf(`{"error":"subagent_round_limit_exceeded","limit":%d}`, maxSubagentDispatchesPerRound)
	}

	existingChildren, _ := c.runRepository.ListChildrenByParentRunID(parentRun.ID)
	if len(existingChildren)+len(rawTasks) > maxSubagentDispatchesPerRun {
		return false, fmt.Sprintf(`{"error":"subagent_total_limit_exceeded","limit":%d}`, maxSubagentDispatchesPerRun)
	}

	available, err := c.subagentService.ListEnabledSubagentsForUser(parentRun.OwnerID)
	if err != nil {
		return false, `{"error":"subagent_lookup_failed"}`
	}
	bySlug := map[string]subentity.SubagentEntity{}
	for _, s := range available {
		bySlug[s.Slug] = s
	}

	type preparedChild struct {
		sub  subentity.SubagentEntity
		task string
	}
	var items []preparedChild
	for _, rt := range rawTasks {
		tm, ok := rt.(map[string]any)
		if !ok {
			return false, `{"error":"subagent_task_invalid"}`
		}
		slug, _ := tm["subagent_slug"].(string)
		task, _ := tm["task"].(string)
		slug = strings.TrimSpace(slug)
		task = strings.TrimSpace(task)
		if slug == "" || task == "" {
			return false, `{"error":"subagent_task_invalid"}`
		}
		sub, ok := bySlug[slug]
		if !ok {
			return false, fmt.Sprintf(`{"error":"subagent_not_found","slug":%q}`, slug)
		}
		items = append(items, preparedChild{sub: sub, task: task})
	}

	now := config.NowUTC()
	var createdRuns []runentity.RunEntity
	err = c.db.Transaction(func(tx *gorm.DB) error {
		rm := c.runRepository.WithDB(tx)
		for _, item := range items {
			subRunID := common.NewID("run")
			profileID := ""
			if item.sub.ModelProfileID != nil && *item.sub.ModelProfileID != "" {
				profileID = *item.sub.ModelProfileID
			} else if parentRun.ModelConfigVersionID != nil {
				profileID = *parentRun.ModelConfigVersionID
			}
			snapMap := map[string]any(parentRun.ModelSnapshotJSON)
			mcvID := parentRun.ModelConfigVersionID
			if profileID != "" && c.modelProfileService != nil {
				if snap, err := c.modelProfileService.BuildModelSnapshot(profileID); err == nil && snap != nil {
					b, _ := json.Marshal(snap)
					_ = json.Unmarshal(b, &snapMap)
					id := snap.ID
					mcvID = &id
				}
			}

			rootID := parentRun.ID
			if parentRun.RootRunID != nil {
				rootID = *parentRun.RootRunID
			}
			pid := parentRun.ID
			ptcID := tcRecord.ID
			subID := item.sub.ID
			subSlug := item.sub.Slug
			subName := item.sub.Name
			subPrompt := item.sub.SystemPrompt
			allowed := []string(item.sub.AllowedToolIDs)
			if allowed == nil {
				allowed = []string{}
			}
			subRun := runentity.RunEntity{
				ID:                   subRunID,
				SessionID:            parentRun.SessionID,
				OwnerID:              parentRun.OwnerID,
				Status:               "queued",
				ModelConfigVersionID: mcvID,
				ModelSnapshotJSON:    typehandler.JSONMap(snapMap),
				InputFileIDs:         parentRun.InputFileIDs,
				KnowledgeBaseIDs:     parentRun.KnowledgeBaseIDs,
				ToolSnapshot:         typehandler.JSONMap{"allowed_tool_ids": allowed},
				AuthSessionID:        parentRun.AuthSessionID,
				Usage:                typehandler.JSONMap{},
				QueuedAt:             &now,
				CreatedAt:            now,
				UpdatedAt:            now,
				ParentRunID:          &pid,
				RootRunID:            &rootID,
				ParentToolCallID:     &ptcID,
				Depth:                parentRun.Depth + 1,
				SubagentProfileID:    &subID,
				SubagentSlug:         &subSlug,
				SubagentName:         &subName,
				SubagentSystemPrompt: &subPrompt,
				MaxLlmRequests:       item.sub.MaxLlmRequests,
				TimeoutSeconds:       item.sub.TimeoutSeconds,
			}
			if err := rm.Insert(&subRun); err != nil {
				return err
			}
			if _, err := c.execMsgWriter.WriteParts("", parentRun.SessionID, subRunID, "user", []any{
				map[string]any{"type": "text", "text": item.task},
			}, nil, nil, &now); err != nil {
				return err
			}
			createdRuns = append(createdRuns, subRun)
		}

		parentRun.Status = "waiting_for_subagents"
		parentRun.UpdatedAt = now
		return rm.UpdateByID(parentRun)
	})
	if err != nil {
		return false, `{"error":"subagent_dispatch_failed"}`
	}

	if c.eventPublisher != nil {
		_, _ = c.eventPublisher.Publish(ctx, parentRun.ID, parentRun.SessionID, "waiting_for_subagents", map[string]any{
			"tool_call_id": tcRecord.ToolCallID,
			"count":        len(createdRuns),
		})
		for _, ch := range createdRuns {
			_, _ = c.eventPublisher.Publish(ctx, parentRun.ID, parentRun.SessionID, "subagent_status_changed", map[string]any{
				"subagent_run_id": ch.ID,
				"subagent_slug":   ch.SubagentSlug,
				"status":          ch.Status,
			})
		}
	}
	return true, ""
}

func (c *SubagentRunCoordinator) OnSubRunTerminal(
	ctx context.Context,
	subRun *runentity.RunEntity,
	terminalStatus string,
	answerText string,
	errCode *string,
) {
	if subRun == nil || subRun.ParentRunID == nil {
		return
	}
	parentID := *subRun.ParentRunID
	now := config.NowUTC()

	var resumedParent bool
	_ = c.db.Transaction(func(tx *gorm.DB) error {
		rm := c.runRepository.WithDB(tx)
		parent, err := rm.SelectByIDForUpdate(parentID)
		if err != nil || parent == nil {
			return err
		}
		children, err := rm.ListChildrenByParentRunIDForUpdate(parentID)
		if err != nil {
			return err
		}

		allTerminal := true
		for _, ch := range children {
			if ch.Status != "completed" && ch.Status != "failed" && ch.Status != "cancelled" {
				allTerminal = false
				break
			}
		}

		if subRun.ParentToolCallID != nil && allTerminal {
			tc, err := c.toolCallRepository.WithDB(tx).SelectByIDAndRun(*subRun.ParentToolCallID, parentID)
			if err == nil && tc != nil && tc.ResultMessageID == nil {
				var results []map[string]any
				for _, ch := range children {
					if ch.ParentToolCallID != nil && *ch.ParentToolCallID == tc.ID {
						entry := map[string]any{
							"run_id":        ch.ID,
							"subagent_slug": ch.SubagentSlug,
							"status":        ch.Status,
						}
						if ch.ID == subRun.ID && answerText != "" {
							entry["output"] = answerText
						} else if ch.SafeErrorCode != nil {
							entry["error_code"] = *ch.SafeErrorCode
						}
						results = append(results, entry)
					}
				}
				outBytes, _ := json.Marshal(map[string]any{"results": results})
				resID, _ := c.execMsgWriter.WriteToolResult("", parent.SessionID, parentID, tc.ToolCallID, string(outBytes), &now)
				tc.Status = "completed"
				tc.FinishedAt = &now
				tc.ResultMessageID = &resID
				_ = c.toolCallRepository.WithDB(tx).UpdateByID(tc)
			}
		}

		if allTerminal && parent.Status == "waiting_for_subagents" {
			parent.Status = "queued"
			parent.QueuedAt = &now
			parent.UpdatedAt = now
			if err := rm.UpdateByID(parent); err != nil {
				return err
			}
			resumedParent = true
		}
		return nil
	})

	if c.eventPublisher != nil {
		_, _ = c.eventPublisher.Publish(ctx, parentID, subRun.SessionID, "subagent_status_changed", map[string]any{
			"subagent_run_id": subRun.ID,
			"subagent_slug":   subRun.SubagentSlug,
			"status":          terminalStatus,
			"error_code":      errCode,
		})
		if resumedParent {
			_, _ = c.eventPublisher.Publish(ctx, parentID, subRun.SessionID, "subagents_resumed", map[string]any{
				"run_id": parentID,
			})
		}
	}
}
