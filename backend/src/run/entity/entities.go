package entity

import (
	"time"

	"athena-golang/src/config/typehandler"
)

type RunEntity struct {
	ID                         string                 `gorm:"column:id;primaryKey"`
	SessionID                  string                 `gorm:"column:session_id"`
	OwnerID                    string                 `gorm:"column:owner_id"`
	Status                     string                 `gorm:"column:status"`
	TriggerMessageID           *string                `gorm:"column:trigger_message_id"`
	ContextCutoffSequence      *int64                 `gorm:"column:context_cutoff_sequence"`
	RetryOfRunID               *string                `gorm:"column:retry_of_run_id"`
	ModelConfigVersionID       *string                `gorm:"column:model_config_version_id"`
	ModelSnapshotJSON          typehandler.JSONMap    `gorm:"column:model_snapshot_json;type:jsonb"`
	MainPromptVersionID        *string                `gorm:"column:main_prompt_version_id"`
	CompressionPromptVersionID *string                `gorm:"column:compression_prompt_version_id"`
	CompressionPolicyVersionID *string                `gorm:"column:compression_policy_version_id"`
	SkillSnapshot              typehandler.JSONMap    `gorm:"column:skill_snapshot;type:jsonb"`
	InputFileIDs               typehandler.StringList `gorm:"column:input_file_ids;type:jsonb"`
	KnowledgeBaseIDs           typehandler.StringList `gorm:"column:knowledge_base_ids;type:jsonb"`
	ToolSnapshot               typehandler.JSONMap    `gorm:"column:tool_snapshot;type:jsonb"`
	AuthSessionID              *string                `gorm:"column:auth_session_id"`
	LlmRequestCount            int64                  `gorm:"column:llm_request_count"`
	EventSequence              int64                  `gorm:"column:event_sequence"`
	ExecutionEpoch             int64                  `gorm:"column:execution_epoch"`
	WorkerID                   *string                `gorm:"column:worker_id"`
	LeaseExpiresAt             *time.Time             `gorm:"column:lease_expires_at"`
	ExecutionStartedAt         *time.Time             `gorm:"column:execution_started_at"`
	ExecutionDeadlineAt        *time.Time             `gorm:"column:execution_deadline_at"`
	QueuedAt                   *time.Time             `gorm:"column:queued_at"`
	FirstStartedAt             *time.Time             `gorm:"column:first_started_at"`
	FinishedAt                 *time.Time             `gorm:"column:finished_at"`
	CreatedAt                  time.Time              `gorm:"column:created_at"`
	UpdatedAt                  time.Time              `gorm:"column:updated_at"`
	CancelRequestedAt          *time.Time             `gorm:"column:cancel_requested_at"`
	SafeErrorCode              *string                `gorm:"column:safe_error_code"`
	ReportMessageID            *string                `gorm:"column:report_message_id"`
	Usage                      typehandler.JSONMap    `gorm:"column:usage;type:jsonb"`
	ParentRunID                *string                `gorm:"column:parent_run_id"`
	RootRunID                  *string                `gorm:"column:root_run_id"`
	ParentToolCallID           *string                `gorm:"column:parent_tool_call_id"`
	Depth                      int                    `gorm:"column:depth"`
	SubagentProfileID          *string                `gorm:"column:subagent_profile_id"`
	SubagentSlug               *string                `gorm:"column:subagent_slug"`
	SubagentName               *string                `gorm:"column:subagent_name"`
	SubagentSystemPrompt       *string                `gorm:"column:subagent_system_prompt"`
	MaxLlmRequests             *int                   `gorm:"column:max_llm_requests"`
	TimeoutSeconds             *int                   `gorm:"column:timeout_seconds"`
	HasReasoning               bool                   `gorm:"column:has_reasoning;->"`
}

func (RunEntity) TableName() string { return "runs" }

type RunEventEntity struct {
	ID        string              `gorm:"column:id;primaryKey"`
	RunID     string              `gorm:"column:run_id"`
	SessionID string              `gorm:"column:session_id"`
	Sequence  int64               `gorm:"column:sequence"`
	Type      string              `gorm:"column:type"`
	CreatedAt time.Time           `gorm:"column:created_at"`
	Payload   typehandler.JSONMap `gorm:"column:payload;type:jsonb"`
}

func (RunEventEntity) TableName() string { return "run_events" }

type RunToolCallEntity struct {
	ID                    string              `gorm:"column:id;primaryKey"`
	RunID                 string              `gorm:"column:run_id"`
	SessionID             string              `gorm:"column:session_id"`
	ToolCallID            string              `gorm:"column:tool_call_id"`
	Ordinal               int64               `gorm:"column:ordinal"`
	ToolID                string              `gorm:"column:tool_id"`
	ToolKind              string              `gorm:"column:tool_kind"`
	ModelName             string              `gorm:"column:model_name"`
	ExecutionEpoch        int64               `gorm:"column:execution_epoch"`
	Status                string              `gorm:"column:status"`
	CallMessageID         *string             `gorm:"column:call_message_id"`
	ResultMessageID       *string             `gorm:"column:result_message_id"`
	RequiresApproval      bool                `gorm:"column:requires_approval"`
	RequestedAt           *time.Time          `gorm:"column:requested_at"`
	ApprovalDecision      *string             `gorm:"column:approval_decision"`
	ApprovalDecidedAt     *time.Time          `gorm:"column:approval_decided_at"`
	ApprovedPayloadSHA256 *string             `gorm:"column:approved_payload_sha256"`
	StartedAt             *time.Time          `gorm:"column:started_at"`
	FinishedAt            *time.Time          `gorm:"column:finished_at"`
	SafeErrorCode         *string             `gorm:"column:safe_error_code"`
	Outcome               typehandler.JSONMap `gorm:"column:outcome;type:jsonb"`
	SafeSkillProjection   typehandler.JSONMap `gorm:"column:safe_skill_projection;type:jsonb"`
	Round                 int64               `gorm:"column:round"`
}

func (RunToolCallEntity) TableName() string { return "run_tool_calls" }

type RunInputRequestEntity struct {
	ID         string              `gorm:"column:id;primaryKey"`
	RunID      string              `gorm:"column:run_id"`
	SessionID  string              `gorm:"column:session_id"`
	Status     string              `gorm:"column:status"`
	Prompt     string              `gorm:"column:prompt"`
	SchemaJSON typehandler.JSONMap `gorm:"column:schema_json;type:jsonb"`
	AnswerText *string             `gorm:"column:answer_text"`
	CreatedAt  time.Time           `gorm:"column:created_at"`
	AnsweredAt *time.Time          `gorm:"column:answered_at"`
}

func (RunInputRequestEntity) TableName() string { return "run_input_requests" }

type RunRequestEntity struct {
	ID                 string    `gorm:"column:id;primaryKey"`
	SessionID          string    `gorm:"column:session_id"`
	OwnerID            string    `gorm:"column:owner_id"`
	IdempotencyKey     string    `gorm:"column:idempotency_key"`
	RequestFingerprint string    `gorm:"column:request_fingerprint"`
	RunID              string    `gorm:"column:run_id"`
	CreatedAt          time.Time `gorm:"column:created_at"`
}

func (RunRequestEntity) TableName() string { return "run_requests" }

type SessionContextSummaryEntity struct {
	ID                         string    `gorm:"column:id;primaryKey"`
	SessionID                  string    `gorm:"column:session_id"`
	OwnerID                    string    `gorm:"column:owner_id"`
	ThroughSequence            int64     `gorm:"column:covered_through_sequence"`
	ParentSummaryID            *string   `gorm:"column:parent_summary_id"`
	SummaryText                string    `gorm:"column:text"`
	RunID                      string    `gorm:"column:run_id"`
	ExecutionEpoch             int64     `gorm:"column:execution_epoch"`
	OperationID                string    `gorm:"column:operation_id"`
	PolicyVersionID            string    `gorm:"column:policy_version_id"`
	CompressionModelVersionID  string    `gorm:"column:compression_model_version_id"`
	CompressionPromptVersionID string    `gorm:"column:compression_prompt_version_id"`
	CreatedAt                  time.Time `gorm:"column:created_at"`
}

func (SessionContextSummaryEntity) TableName() string { return "session_context_summaries" }

type RunReasoningRoundEntity struct {
	RunID     string    `gorm:"column:run_id;primaryKey"`
	RoundNo   int64     `gorm:"column:round_no;primaryKey"`
	Text      string    `gorm:"column:text"`
	CreatedAt time.Time `gorm:"column:created_at"`
}

func (RunReasoningRoundEntity) TableName() string { return "run_reasoning_rounds" }
