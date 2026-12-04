package run

import (
	"context"
	"encoding/json"
	"strings"

	messageentity "athena-golang/src/message/entity"
	runentity "athena-golang/src/run/entity"
)

func (s *RunService) projectInputInteractions(ctx context.Context, r runentity.Run, dto *RunDTO) error {
	var requests []runentity.RunInputRequest
	if err := s.db.WithContext(ctx).Where("run_id = ? AND session_id = ?", r.ID, r.SessionID).
		Order("created_at ASC, id ASC").Find(&requests).Error; err != nil {
		return err
	}
	if len(requests) == 0 {
		return nil
	}
	ids := make([]string, 0, len(requests)*2)
	for _, request := range requests {
		ids = append(ids, request.QuestionMessageID)
		if request.AnswerMessageID != nil {
			ids = append(ids, *request.AnswerMessageID)
		}
	}
	var messages []messageentity.ConversationMessage
	if err := s.db.WithContext(ctx).Select("id", "parts").Where("session_id = ? AND id IN ?", r.SessionID, ids).
		Find(&messages).Error; err != nil {
		return err
	}
	text := make(map[string]string, len(messages))
	for _, message := range messages {
		var parts []struct {
			Type string `json:"type"`
			Text string `json:"text"`
		}
		var combined strings.Builder
		if json.Unmarshal(message.Parts, &parts) == nil {
			for _, part := range parts {
				if part.Type == "text" {
					combined.WriteString(part.Text)
				}
			}
		}
		text[message.ID] = combined.String()
	}
	for _, request := range requests {
		var answer any
		if request.AnswerMessageID != nil {
			answer = text[*request.AnswerMessageID]
		}
		dto.InputInteractions = append(dto.InputInteractions, map[string]any{
			"input_request_id": request.ID, "question_text": text[request.QuestionMessageID], "answer_text": answer,
			"status": request.Status, "created_at": request.CreatedAt, "answered_at": request.AnsweredAt,
		})
	}
	return nil
}
