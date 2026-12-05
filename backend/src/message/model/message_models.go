package model

import (
	"time"

	"athena-golang/src/message/entity"
)

type ConversationMessageResponse struct {
	ID               string     `json:"id"`
	SessionID        string     `json:"session_id"`
	Role             string     `json:"role"`
	Status           string     `json:"status"`
	Sequence         int64      `json:"sequence"`
	Parts            []any      `json:"parts"`
	ReplyToMessageID *string    `json:"reply_to_message_id"`
	RunID            *string    `json:"run_id"`
	ContextTurnID    *string    `json:"context_turn_id"`
	ClientMessageID  *string    `json:"client_message_id"`
	CreatedAt        time.Time  `json:"created_at"`
	CompletedAt      *time.Time `json:"completed_at"`
	HasReasoning     bool       `json:"has_reasoning"`
}

func ConversationMessageResponseFromEntity(e *entity.ConversationMessageEntity) ConversationMessageResponse {
	parts := []any(e.Parts)
	if parts == nil {
		parts = []any{}
	}
	return ConversationMessageResponse{
		ID:               e.ID,
		SessionID:        e.SessionID,
		Role:             e.Role,
		Status:           e.Status,
		Sequence:         e.Sequence,
		Parts:            parts,
		ReplyToMessageID: e.ReplyToMessageID,
		RunID:            e.RunID,
		ContextTurnID:    e.ContextTurnID,
		ClientMessageID:  e.ClientMessageID,
		CreatedAt:        e.CreatedAt,
		CompletedAt:      e.CompletedAt,
		HasReasoning:     e.HasReasoning,
	}
}

type ConversationMessageListResponse struct {
	Items              []ConversationMessageResponse `json:"items"`
	NextBeforeSequence *int64                        `json:"next_before_sequence"`
}
