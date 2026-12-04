package entity

import (
	"time"
)

// LLMModelProfileVersion 对应 llm_model_profile_versions 表。
type LLMModelProfileVersion struct {
	ID                        string     `gorm:"column:id;primaryKey;type:varchar(64)"`
	Name                      string     `gorm:"column:name;type:varchar(120);not null"`
	Protocol                  string     `gorm:"column:protocol;type:varchar(32);not null"`
	BaseURL                   string     `gorm:"column:base_url;type:varchar(2048);not null"`
	Model                     string     `gorm:"column:model;type:varchar(200);not null"`
	APIKeyCiphertext          []byte     `gorm:"column:api_key_ciphertext;type:bytea;not null"`
	APIKeyNonce               []byte     `gorm:"column:api_key_nonce;type:bytea;not null"`
	APIKeyKeyVersion          int        `gorm:"column:api_key_key_version;not null"`
	ContextWindowTokens       int        `gorm:"column:context_window_tokens;not null"`
	TokenizerEncoding         string     `gorm:"column:tokenizer_encoding;type:varchar(32);not null"`
	SupportsStream            bool       `gorm:"column:supports_stream;not null;default:true"`
	SupportsTools             bool       `gorm:"column:supports_tools;not null;default:true"`
	SupportsParallelToolCalls bool       `gorm:"column:supports_parallel_tool_calls;not null;default:false"`
	MaxOutputTokens           int        `gorm:"column:max_output_tokens;not null"`
	RequestTimeoutSeconds     int        `gorm:"column:request_timeout_seconds;not null"`
	ExecutionTimeoutSeconds   int        `gorm:"column:execution_timeout_seconds;not null"`
	MaxConcurrency            int        `gorm:"column:max_concurrency;not null"`
	Temperature               *float64   `gorm:"column:temperature;type:double precision"`
	Enabled                   bool       `gorm:"column:enabled;not null;default:true"`
	VisibleToUsers            bool       `gorm:"column:visible_to_users;not null;default:true"`
	ScenarioLabel             *string    `gorm:"column:scenario_label;type:varchar(64)"`
	ScenarioDescription       *string    `gorm:"column:scenario_description;type:varchar(255)"`
	SupportsVision            bool       `gorm:"column:supports_vision;not null;default:false"`
	DeletedAt                 *time.Time `gorm:"column:deleted_at;type:timestamptz"`
	Version                   int        `gorm:"column:version;not null;default:1"`
	CreatedAt                 time.Time  `gorm:"column:created_at;type:timestamptz;not null"`
	UpdatedAt                 time.Time  `gorm:"column:updated_at;type:timestamptz;not null"`
}

func (LLMModelProfileVersion) TableName() string { return "llm_model_profile_versions" }
