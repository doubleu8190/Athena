package entity

import (
	"athena-golang/src/common"
	"time"
)

// Run 对应 runs 表。
type Run struct {
	HasReasoning               bool           `gorm:"column:has_reasoning;->;-:migration"`
	ID                         string         `gorm:"column:id;primaryKey;type:varchar(128)"`
	SessionID                  string         `gorm:"column:session_id;type:varchar(64);not null"`
	OwnerID                    string         `gorm:"column:owner_id;type:varchar(128);not null"`
	Status                     string         `gorm:"column:status;type:varchar(32);not null"`
	TriggerMessageID           string         `gorm:"column:trigger_message_id;type:varchar(64);not null"`
	ContextCutoffSequence      int64          `gorm:"column:context_cutoff_sequence;not null"`
	RetryOfRunID               *string        `gorm:"column:retry_of_run_id;type:varchar(128)"`
	ModelConfigVersionID       string         `gorm:"column:model_config_version_id;type:varchar(64);not null"`
	ModelSnapshotJSON          common.JSONMap `gorm:"column:model_snapshot_json;type:jsonb;not null"`
	MainPromptVersionID        string         `gorm:"column:main_prompt_version_id;type:varchar(128);not null"`
	CompressionPromptVersionID string         `gorm:"column:compression_prompt_version_id;type:varchar(128);not null"`
	CompressionPolicyVersionID *string        `gorm:"column:compression_policy_version_id;type:varchar(64)"`
	SkillSnapshot              common.JSONRaw `gorm:"column:skill_snapshot;type:jsonb"`
	InputFileIDs               common.JSONRaw `gorm:"column:input_file_ids;type:jsonb;not null;default:'[]'"`
	KnowledgeBaseIDs           common.JSONRaw `gorm:"column:knowledge_base_ids;type:jsonb"`
	ToolSnapshot               common.JSONRaw `gorm:"column:tool_snapshot;type:jsonb"`
	AuthSessionID              *string        `gorm:"column:auth_session_id;type:varchar(128)"`
	LLMRequestCount            int64          `gorm:"column:llm_request_count;not null;default:0"`
	EventSequence              int64          `gorm:"column:event_sequence;not null;default:0"`
	ExecutionEpoch             int64          `gorm:"column:execution_epoch;not null;default:0"`
	WorkerID                   *string        `gorm:"column:worker_id;type:varchar(128)"`
	LeaseExpiresAt             *time.Time     `gorm:"column:lease_expires_at;type:timestamptz"`
	ExecutionStartedAt         *time.Time     `gorm:"column:execution_started_at;type:timestamptz"`
	ExecutionDeadlineAt        *time.Time     `gorm:"column:execution_deadline_at;type:timestamptz"`
	QueuedAt                   time.Time      `gorm:"column:queued_at;type:timestamptz;not null"`
	FirstStartedAt             *time.Time     `gorm:"column:first_started_at;type:timestamptz"`
	FinishedAt                 *time.Time     `gorm:"column:finished_at;type:timestamptz"`
	CreatedAt                  time.Time      `gorm:"column:created_at;type:timestamptz;not null"`
	UpdatedAt                  time.Time      `gorm:"column:updated_at;type:timestamptz;not null"`
	CancelRequestedAt          *time.Time     `gorm:"column:cancel_requested_at;type:timestamptz"`
	SafeErrorCode              *string        `gorm:"column:safe_error_code;type:varchar(128)"`
	ReportMessageID            *string        `gorm:"column:report_message_id;type:varchar(64)"`
	Usage                      common.JSONMap `gorm:"column:usage;type:jsonb;not null;default:'{}'"`
	ParentRunID                *string        `gorm:"column:parent_run_id;type:varchar(128)"`
	RootRunID                  *string        `gorm:"column:root_run_id;type:varchar(128)"`
	ParentToolCallID           *string        `gorm:"column:parent_tool_call_id;type:varchar(256)"`
	Depth                      int            `gorm:"column:depth;not null;default:0"`
	SubagentProfileID          *string        `gorm:"column:subagent_profile_id;type:varchar(64)"`
	SubagentSlug               *string        `gorm:"column:subagent_slug;type:varchar(64)"`
	SubagentName               *string        `gorm:"column:subagent_name;type:varchar(100)"`
	SubagentSystemPrompt       *string        `gorm:"column:subagent_system_prompt;type:text"`
	MaxLLMRequests             *int           `gorm:"column:max_llm_requests"`
	TimeoutSeconds             *int           `gorm:"column:timeout_seconds"`
}

func (Run) TableName() string { return "runs" }
