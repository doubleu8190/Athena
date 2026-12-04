package run

import (
	"context"

	runentity "athena-golang/src/run/entity"
)

func (s *RunService) projectSubagents(ctx context.Context, parent runentity.Run, dto *RunDTO) error {
	var children []runentity.Run
	if err := s.db.WithContext(ctx).
		Where("parent_run_id = ? AND session_id = ? AND owner_id = ?", parent.ID, parent.SessionID, parent.OwnerID).
		Order("created_at ASC, id ASC").Find(&children).Error; err != nil {
		return err
	}
	if len(children) == 0 {
		return nil
	}
	var calls []runentity.RunToolCall
	if err := s.db.WithContext(ctx).Where("run_id = ? AND model_name = 'dispatch_subagents'", parent.ID).Find(&calls).Error; err != nil {
		return err
	}
	byCall := make(map[string]runentity.RunToolCall, len(calls))
	for _, call := range calls {
		byCall[call.ToolCallID] = call
	}
	for i, child := range children {
		if child.ParentToolCallID == nil {
			continue
		}
		call := byCall[*child.ParentToolCallID]
		base := struct {
			ID      string  `json:"sub_run_id"`
			Slug    *string `json:"subagent_slug"`
			Name    *string `json:"subagent_name"`
			Index   any     `json:"task_index"`
			Summary string  `json:"task_summary"`
		}{ID: child.ID, Slug: child.SubagentSlug, Name: child.SubagentName, Index: i + 1}
		if index := call.Outcome["task_index"]; index != nil {
			base.Index = index
		}
		base.Summary, _ = call.Outcome["summary"].(string)
		dto.SubagentTasks = append(dto.SubagentTasks, map[string]any{
			"sub_run_id": base.ID, "subagent_slug": base.Slug, "subagent_name": base.Name,
			"task_index": base.Index, "task_summary": base.Summary,
			"parent_tool_call_id": child.ParentToolCallID, "subagent_profile_id": child.SubagentProfileID,
			"status": child.Status, "created_at": child.CreatedAt, "first_started_at": child.FirstStartedAt,
			"finished_at": child.FinishedAt, "safe_error_code": child.SafeErrorCode,
		})
		if child.Status == StatusWaitingForApproval || child.Status == StatusWaitingForInput {
			childDTO, err := s.Get(ctx, parent.SessionID, parent.OwnerID, child.ID)
			if err != nil {
				return err
			}
			if request := childDTO.PendingInputRequest; request != nil {
				for _, item := range childDTO.InputInteractions {
					interaction, ok := item.(map[string]any)
					if !ok || interaction["input_request_id"] != request.ID {
						continue
					}
					dto.PendingSubagentInputs = append(dto.PendingSubagentInputs, map[string]any{
						"sub_run_id": base.ID, "subagent_slug": base.Slug, "subagent_name": base.Name,
						"task_index": base.Index, "task_summary": base.Summary, "input_request_id": request.ID,
						"question_message_id": request.QuestionMessageID, "question_text": interaction["question_text"],
						"created_at": request.CreatedAt,
					})
					break
				}
			}
			for _, approval := range childDTO.PendingApprovals {
				dto.PendingSubagentApprovals = append(dto.PendingSubagentApprovals, struct {
					PendingApprovalDTO
					ID      string  `json:"sub_run_id"`
					Slug    *string `json:"subagent_slug"`
					Name    *string `json:"subagent_name"`
					Index   any     `json:"task_index"`
					Summary string  `json:"task_summary"`
				}{approval, base.ID, base.Slug, base.Name, base.Index, base.Summary})
			}
		}
	}
	return nil
}
