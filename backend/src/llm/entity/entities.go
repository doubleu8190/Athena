package entity

import "time"

type LlmModelProfileVersionEntity struct {
	ID                        string     `gorm:"column:id;primaryKey"`
	Name                      string     `gorm:"column:name"`
	Protocol                  string     `gorm:"column:protocol"`
	BaseURL                   string     `gorm:"column:base_url"`
	Model                     string     `gorm:"column:model"`
	APIKeyCiphertext          []byte     `gorm:"column:api_key_ciphertext"`
	APIKeyNonce               []byte     `gorm:"column:api_key_nonce"`
	APIKeyKeyVersion          int        `gorm:"column:api_key_key_version"`
	ContextWindowTokens       int        `gorm:"column:context_window_tokens"`
	TokenizerEncoding         string     `gorm:"column:tokenizer_encoding"`
	SupportsStream            bool       `gorm:"column:supports_stream"`
	SupportsTools             bool       `gorm:"column:supports_tools"`
	SupportsParallelToolCalls bool       `gorm:"column:supports_parallel_tool_calls"`
	MaxOutputTokens           int        `gorm:"column:max_output_tokens"`
	RequestTimeoutSeconds     int        `gorm:"column:request_timeout_seconds"`
	ExecutionTimeoutSeconds   int        `gorm:"column:execution_timeout_seconds"`
	MaxConcurrency            int        `gorm:"column:max_concurrency"`
	Temperature               *float64   `gorm:"column:temperature"`
	Enabled                   bool       `gorm:"column:enabled"`
	VisibleToUsers            bool       `gorm:"column:visible_to_users"`
	ScenarioLabel             *string    `gorm:"column:scenario_label"`
	ScenarioDescription       *string    `gorm:"column:scenario_description"`
	SupportsVision            bool       `gorm:"column:supports_vision"`
	DeletedAt                 *time.Time `gorm:"column:deleted_at"`
	Version                   int        `gorm:"column:version"`
	CreatedAt                 time.Time  `gorm:"column:created_at"`
	UpdatedAt                 time.Time  `gorm:"column:updated_at"`
}

func (LlmModelProfileVersionEntity) TableName() string { return "llm_model_profile_versions" }

type LlmDefaultModelProfileEntity struct {
	SingletonID int    `gorm:"column:singleton_id;primaryKey"`
	ProfileID   string `gorm:"column:profile_id"`
}

func (LlmDefaultModelProfileEntity) TableName() string { return "llm_default_model_profile" }

type LlmCompressionPolicyVersionEntity struct {
	ID                        string    `gorm:"column:id;primaryKey"`
	CompressionModelProfileID string    `gorm:"column:compression_model_profile_id"`
	TriggerTokens             int64     `gorm:"column:trigger_tokens"`
	RecentRatio               float64   `gorm:"column:recent_ratio"`
	RecentTokenCap            int64     `gorm:"column:recent_token_cap"`
	SummaryRatio              float64   `gorm:"column:summary_ratio"`
	SummaryTokenCap           int64     `gorm:"column:summary_token_cap"`
	CreatedAt                 time.Time `gorm:"column:created_at"`
}

func (LlmCompressionPolicyVersionEntity) TableName() string { return "llm_compression_policy_versions" }

type LlmCurrentCompressionPolicyEntity struct {
	SingletonID     int    `gorm:"column:singleton_id;primaryKey"`
	PolicyVersionID string `gorm:"column:policy_version_id"`
}

func (LlmCurrentCompressionPolicyEntity) TableName() string { return "llm_current_compression_policy" }
