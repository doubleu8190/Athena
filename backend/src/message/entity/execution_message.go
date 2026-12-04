package entity

import (
	"athena-golang/src/common"
	"time"
)

// ExecutionMessage 对应 execution_messages 表。
type ExecutionMessage struct {
	ID              string         `gorm:"column:id;primaryKey;type:varchar(64)"`
	SessionID       string         `gorm:"column:session_id;type:varchar(64);not null"`
	RunID           string         `gorm:"column:run_id;type:varchar(128);not null"`
	ThreadID        string         `gorm:"column:thread_id;type:varchar(128);not null"`
	Sequence        int64          `gorm:"column:sequence;not null"`
	Role            string         `gorm:"column:role;type:varchar(32);not null"`
	Parts           common.JSONRaw `gorm:"column:parts;type:jsonb;not null"`
	ToolCallID      *string        `gorm:"column:tool_call_id;type:varchar(128)"`
	SourceMessageID *string        `gorm:"column:source_message_id;type:varchar(64)"`
	CreatedAt       time.Time      `gorm:"column:created_at;type:timestamptz;not null"`
	Metadata        common.JSONMap `gorm:"column:metadata;type:jsonb;not null"`
}

func (ExecutionMessage) TableName() string { return "execution_messages" }
