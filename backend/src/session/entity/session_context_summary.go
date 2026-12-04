package entity

import (
	"time"
)

// SessionContextSummary 对应 session_context_summaries 表。
type SessionContextSummary struct {
	ID                         string    `gorm:"column:id;primaryKey;type:varchar(128)"`
	SessionID                  string    `gorm:"column:session_id;type:varchar(64);not null"`
	OwnerID                    string    `gorm:"column:owner_id;type:varchar(128);not null"`
	CoveredThroughSequence     int64     `gorm:"column:covered_through_sequence;not null"`
	ParentSummaryID            *string   `gorm:"column:parent_summary_id;type:varchar(128)"`
	Text                       string    `gorm:"column:text;type:text;not null"`
	RunID                      string    `gorm:"column:run_id;type:varchar(128);not null"`
	ExecutionEpoch             int64     `gorm:"column:execution_epoch;not null"`
	OperationID                string    `gorm:"column:operation_id;type:varchar(128);not null"`
	PolicyVersionID            string    `gorm:"column:policy_version_id;type:varchar(64);not null"`
	CompressionModelVersionID  string    `gorm:"column:compression_model_version_id;type:varchar(64);not null"`
	CompressionPromptVersionID string    `gorm:"column:compression_prompt_version_id;type:varchar(128);not null"`
	CreatedAt                  time.Time `gorm:"column:created_at;type:timestamptz;not null"`
}

func (SessionContextSummary) TableName() string { return "session_context_summaries" }
