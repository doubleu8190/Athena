package entity

import (
	"time"
)

// LLMCompressionPolicyVersion 对应 llm_compression_policy_versions 表。
type LLMCompressionPolicyVersion struct {
	ID                        string    `gorm:"column:id;primaryKey;type:varchar(64)"`
	CompressionModelProfileID string    `gorm:"column:compression_model_profile_id;type:varchar(64);not null"`
	TriggerTokens             int64     `gorm:"column:trigger_tokens;not null"`
	RecentRatio               float64   `gorm:"column:recent_ratio;type:double precision;not null"`
	RecentTokenCap            int64     `gorm:"column:recent_token_cap;not null"`
	SummaryRatio              float64   `gorm:"column:summary_ratio;type:double precision;not null"`
	SummaryTokenCap           int64     `gorm:"column:summary_token_cap;not null"`
	CreatedAt                 time.Time `gorm:"column:created_at;type:timestamptz;not null"`
}

func (LLMCompressionPolicyVersion) TableName() string { return "llm_compression_policy_versions" }
