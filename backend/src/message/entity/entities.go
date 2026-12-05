package entity

import (
	"time"

	"athena-golang/src/config/typehandler"
)

type ConversationMessageEntity struct {
	ID               string               `gorm:"column:id;primaryKey"`
	SessionID        string               `gorm:"column:session_id"`
	Role             string               `gorm:"column:role"`
	Status           string               `gorm:"column:status"`
	Sequence         int64                `gorm:"column:sequence"`
	Parts            typehandler.JSONList `gorm:"column:parts;type:jsonb"`
	ReplyToMessageID *string              `gorm:"column:reply_to_message_id"`
	RunID            *string              `gorm:"column:run_id"`
	ContextTurnID    *string              `gorm:"column:context_turn_id"`
	ClientMessageID  *string              `gorm:"column:client_message_id"`
	CreatedAt        time.Time            `gorm:"column:created_at"`
	CompletedAt      *time.Time           `gorm:"column:completed_at"`
	Metadata         typehandler.JSONMap  `gorm:"column:metadata;type:jsonb"`
	HasReasoning     bool                 `gorm:"column:has_reasoning;->"`
}

func (ConversationMessageEntity) TableName() string { return "conversation_messages" }

type ExecutionMessageEntity struct {
	ID              string               `gorm:"column:id;primaryKey"`
	SessionID       string               `gorm:"column:session_id"`
	RunID           string               `gorm:"column:run_id"`
	ThreadID        string               `gorm:"column:thread_id"`
	Sequence        int64                `gorm:"column:sequence"`
	Role            string               `gorm:"column:role"`
	Parts           typehandler.JSONList `gorm:"column:parts;type:jsonb"`
	ToolCallID      *string              `gorm:"column:tool_call_id"`
	SourceMessageID *string              `gorm:"column:source_message_id"`
	CreatedAt       time.Time            `gorm:"column:created_at"`
	Metadata        typehandler.JSONMap  `gorm:"column:metadata;type:jsonb"`
}

func (ExecutionMessageEntity) TableName() string { return "execution_messages" }
