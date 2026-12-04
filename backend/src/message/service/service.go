package message

import (
	messageentity "athena-golang/src/message/entity"
	sessionentity "athena-golang/src/session/entity"
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"

	"athena-golang/src/common"
	"gorm.io/gorm"
)

// ConversationMessageDTO 会话消息投影（过滤内部 metadata）。
type ConversationMessageDTO struct {
	Text             string          `json:"text"`
	HasReasoning     bool            `json:"has_reasoning"`
	ID               string          `json:"id"`
	SessionID        string          `json:"session_id"`
	Role             string          `json:"role"`
	Status           string          `json:"status"`
	Sequence         int64           `json:"sequence"`
	Parts            json.RawMessage `json:"parts"`
	ReplyToMessageID *string         `json:"reply_to_message_id"`
	RunID            string          `json:"run_id"`
	ContextTurnID    string          `json:"context_turn_id"`
	CreatedAt        time.Time       `json:"created_at"`
	CompletedAt      *time.Time      `json:"completed_at"`
}

// ConversationMessageListDTO 游标分页响应。
type ConversationMessageListDTO struct {
	Items              []ConversationMessageDTO `json:"items"`
	HasMore            bool                     `json:"has_more"`
	NextBeforeSequence *int64                   `json:"next_before_sequence"`
}

// MessageService 会话消息只读查询服务。
type MessageService struct {
	db *gorm.DB
}

// NewMessageService 创建消息服务。
func NewMessageService(db *gorm.DB) *MessageService {
	return &MessageService{db: db}
}

// ListConversation 按 sequence 游标分页读取当前用户可见的会话消息。
func (s *MessageService) ListConversation(ctx context.Context, sessionID, viewerID string, beforeSequence *int64, limit int) (*ConversationMessageListDTO, error) {
	if limit < 1 || limit > 100 {
		limit = 20
	}
	var sess sessionentity.Session
	if err := s.db.WithContext(ctx).
		Select("id").
		Where("id = ? AND owner_id = ? AND deleted_time IS NULL", sessionID, viewerID).
		First(&sess).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "session_not_found")
		}
		return nil, err
	}

	q := s.db.WithContext(ctx).Model(&messageentity.ConversationMessage{}).
		Select(`conversation_messages.*, EXISTS (
			SELECT 1 FROM runs JOIN run_reasoning_rounds ON run_reasoning_rounds.run_id = runs.id
			WHERE runs.id = conversation_messages.run_id AND runs.report_message_id = conversation_messages.id
				AND runs.depth = 0 AND conversation_messages.role = 'assistant'
		) AS has_reasoning`).
		Where("session_id = ?", sessionID)
	q = q.Where("NOT EXISTS (SELECT 1 FROM runs WHERE runs.id = conversation_messages.run_id AND runs.depth > 0)")
	if beforeSequence != nil {
		q = q.Where("sequence < ?", *beforeSequence)
	}
	var rows []messageentity.ConversationMessage
	if err := q.Order("sequence DESC").Limit(limit + 1).Find(&rows).Error; err != nil {
		return nil, err
	}

	hasMore := len(rows) > limit
	if hasMore {
		rows = rows[:limit]
	}

	// 反转为正序输出
	items := make([]ConversationMessageDTO, 0, len(rows))
	for i := len(rows) - 1; i >= 0; i-- {
		r := rows[i]
		parts := json.RawMessage(r.Parts)
		if len(parts) == 0 {
			parts = json.RawMessage("[]")
		}
		var textParts []struct {
			Type string `json:"type"`
			Text string `json:"text"`
		}
		var combined strings.Builder
		if json.Unmarshal(parts, &textParts) == nil {
			for _, part := range textParts {
				if part.Type == "text" {
					combined.WriteString(part.Text)
				}
			}
		}
		items = append(items, ConversationMessageDTO{
			Text:             combined.String(),
			HasReasoning:     r.HasReasoning,
			ID:               r.ID,
			SessionID:        r.SessionID,
			Role:             r.Role,
			Status:           r.Status,
			Sequence:         r.Sequence,
			Parts:            parts,
			ReplyToMessageID: r.ReplyToMessageID,
			RunID:            r.RunID,
			ContextTurnID:    r.ContextTurnID,
			CreatedAt:        r.CreatedAt,
			CompletedAt:      r.CompletedAt,
		})
	}

	var nextBefore *int64
	if hasMore && len(items) > 0 {
		v := items[0].Sequence
		nextBefore = &v
	}
	return &ConversationMessageListDTO{
		Items:              items,
		HasMore:            hasMore,
		NextBeforeSequence: nextBefore,
	}, nil
}
