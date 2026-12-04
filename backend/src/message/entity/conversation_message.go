package entity

import (
	"athena-golang/src/common"
	"time"
)

// ConversationMessage 对应 conversation_messages 表。
type ConversationMessage struct {
	HasReasoning     bool           `gorm:"column:has_reasoning;->;-:migration"`
	ID               string         `gorm:"column:id;primaryKey;type:varchar(64)"`
	SessionID        string         `gorm:"column:session_id;type:varchar(64);not null"`
	Role             string         `gorm:"column:role;type:varchar(32);not null"`
	Status           string         `gorm:"column:status;type:varchar(32);not null"`
	Sequence         int64          `gorm:"column:sequence;not null"`
	Parts            common.JSONRaw `gorm:"column:parts;type:jsonb;not null"`
	ReplyToMessageID *string        `gorm:"column:reply_to_message_id;type:varchar(64)"`
	RunID            string         `gorm:"column:run_id;type:varchar(128);not null"`
	ContextTurnID    string         `gorm:"column:context_turn_id;type:varchar(64);not null"`
	ClientMessageID  *string        `gorm:"column:client_message_id;type:varchar(128)"`
	CreatedAt        time.Time      `gorm:"column:created_at;type:timestamptz;not null"`
	CompletedAt      *time.Time     `gorm:"column:completed_at;type:timestamptz"`
	Metadata         common.JSONMap `gorm:"column:metadata;type:jsonb;not null"`
}

func (ConversationMessage) TableName() string { return "conversation_messages" }
