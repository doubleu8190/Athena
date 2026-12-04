package run

import (
	"encoding/json"
	"fmt"
	"time"

	"athena-golang/src/sandbox"
	"athena-golang/src/tool/service"
)

const (
	StatusQueued              = "queued"
	StatusRunning             = "running"
	StatusWaitingForInput     = "waiting_for_input"
	StatusWaitingForSubagents = "waiting_for_subagents"
	StatusWaitingForApproval  = "waiting_for_approval"
	StatusCompleted           = "completed"
	StatusFailed              = "failed"
	StatusCancelled           = "cancelled"

	MaxRunSSEEventBytes    = 64 * 1024
	MaxRunSSESnapshotBytes = 512 * 1024
)

// IsTerminalOrWaiting 判断 Run 是否已进入终态或人工等待态。
func IsTerminalOrWaiting(status string) bool {
	switch status {
	case StatusWaitingForInput, StatusWaitingForApproval, StatusCompleted, StatusFailed, StatusCancelled:
		return true
	default:
		return false
	}
}

// IsActiveRunStatus 判断 Run 是否仍处于活跃态（阻止同会话并发提交新 Run）。
func IsActiveRunStatus(status string) bool {
	switch status {
	case StatusQueued, StatusRunning, StatusWaitingForInput, StatusWaitingForApproval, StatusWaitingForSubagents:
		return true
	default:
		return false
	}
}

// PendingInputRequestDTO 待回答输入请求。
type PendingInputRequestDTO struct {
	ID                string    `json:"id"`
	QuestionMessageID string    `json:"question_message_id"`
	Status            string    `json:"status"`
	CreatedAt         time.Time `json:"created_at"`
}

// PendingApprovalDTO 面向业务人员的待审批工具调用投影。
type PendingApprovalDTO struct {
	BatchMessageID        string                   `json:"batch_message_id"`
	Ordinal               int64                    `json:"ordinal"`
	ToolKind              *string                  `json:"tool_kind"`
	HiddenArgumentCount   int                      `json:"hidden_argument_count"`
	SafeSandboxProjection *sandbox.Approval        `json:"safe_sandbox_projection"`
	SafeSkillProjection   map[string]any           `json:"safe_skill_projection"`
	CallID                string                   `json:"call_id"`
	ToolCallID            string                   `json:"tool_call_id"`
	ModelName             string                   `json:"model_name"`
	DisplayName           string                   `json:"display_name"`
	Summary               string                   `json:"approval_summary"`
	FormattedArguments    []tool.FormattedArgument `json:"formatted_arguments"`
	RequestedAt           *time.Time               `json:"requested_at"`
}

// RunDTO Run 详情响应。
type RunDTO struct {
	AssistantMessageID       *string                 `json:"assistant_message_id"`
	ContextCutoffSequence    int64                   `json:"context_cutoff_sequence"`
	CancelRequestedAt        *time.Time              `json:"cancel_requested_at"`
	ModelConfigVersionID     string                  `json:"model_config_version_id"`
	RetryOfRunID             *string                 `json:"retry_of_run_id"`
	InputFileIDs             []string                `json:"input_file_ids"`
	KnowledgeBaseIDs         []string                `json:"knowledge_base_ids"`
	ParentRunID              *string                 `json:"parent_run_id"`
	RootRunID                *string                 `json:"root_run_id"`
	ParentToolCallID         *string                 `json:"parent_tool_call_id"`
	Depth                    int                     `json:"depth"`
	SubagentProfileID        *string                 `json:"subagent_profile_id"`
	SubagentSlug             *string                 `json:"subagent_slug"`
	SubagentName             *string                 `json:"subagent_name"`
	SubagentTasks            []any                   `json:"subagent_tasks"`
	PendingSubagentInputs    []any                   `json:"pending_subagent_inputs"`
	PendingSubagentApprovals []any                   `json:"pending_subagent_approvals"`
	InputInteractions        []any                   `json:"input_interactions"`
	SkillSnapshot            json.RawMessage         `json:"skill_snapshot"`
	RetryWarning             *string                 `json:"retry_warning"`
	HasReasoning             bool                    `json:"has_reasoning"`
	EventSequence            int64                   `json:"event_sequence"`
	ExecutionEpoch           int64                   `json:"execution_epoch"`
	ID                       string                  `json:"id"`
	SessionID                string                  `json:"session_id"`
	Status                   string                  `json:"status"`
	TriggerMessageID         string                  `json:"trigger_message_id"`
	ReportMessageID          *string                 `json:"report_message_id"`
	ModelSnapshot            map[string]any          `json:"model_snapshot"`
	QueuedAt                 time.Time               `json:"queued_at"`
	FirstStartedAt           *time.Time              `json:"first_started_at"`
	FinishedAt               *time.Time              `json:"finished_at"`
	CreatedAt                time.Time               `json:"created_at"`
	UpdatedAt                time.Time               `json:"updated_at"`
	SafeErrorCode            *string                 `json:"safe_error_code"`
	Usage                    map[string]any          `json:"usage"`
	PendingInputRequest      *PendingInputRequestDTO `json:"pending_input"`
	PendingApprovals         []PendingApprovalDTO    `json:"pending_approvals"`
	Replayed                 bool                    `json:"replayed"`
}

// RunEventDTO Run 持久化事件。
type RunEventDTO struct {
	ID        string         `json:"id"`
	RunID     string         `json:"run_id"`
	Sequence  int64          `json:"sequence"`
	Type      string         `json:"type"`
	CreatedAt time.Time      `json:"created_at"`
	Payload   map[string]any `json:"payload"`
}

// RunToolCallDTO 工具调用记录。
type RunToolCallDTO struct {
	ID            string     `json:"id"`
	ToolCallID    string     `json:"tool_call_id"`
	Ordinal       int64      `json:"ordinal"`
	RoundNo       int64      `json:"round_no"`
	ToolID        *string    `json:"tool_id"`
	ToolKind      *string    `json:"tool_kind"`
	ModelName     string     `json:"model_name"`
	DisplayName   string     `json:"display_name"`
	Status        string     `json:"status"`
	StartedAt     *time.Time `json:"started_at"`
	FinishedAt    *time.Time `json:"finished_at"`
	DurationMS    *int64     `json:"duration_ms"`
	SafeErrorCode *string    `json:"safe_error_code"`
	Truncated     bool       `json:"truncated"`
}

type RunToolCallDetailDTO struct {
	RunToolCallDTO
	BusinessSummary       string                   `json:"business_summary"`
	FormattedArguments    []tool.FormattedArgument `json:"formatted_arguments"`
	HiddenArgumentCount   int                      `json:"hidden_argument_count"`
	Outcome               map[string]any           `json:"outcome"`
	Artifacts             []any                    `json:"artifacts"`
	SafeSkillProjection   map[string]any           `json:"safe_skill_projection"`
	SafeSandboxProjection *sandbox.Approval        `json:"safe_sandbox_projection"`
}

// RunStreamEvent SSE 实时流事件信封。
type RunStreamEvent struct {
	RunID          string `json:"run_id"`
	ExecutionEpoch int64  `json:"execution_epoch"`
	Type           string `json:"type"`
	StreamSequence int64  `json:"stream_sequence"`
	Payload        any    `json:"payload"`
}

// FormatSSEWire 将 RunStreamEvent 编码为标准 SSE 帧并校验字节上限。
func FormatSSEWire(evt RunStreamEvent) ([]byte, error) {
	data, err := json.Marshal(evt)
	if err != nil {
		return nil, err
	}
	wire := []byte(fmt.Sprintf("event: %s\nid: %d\ndata: %s\n\n", evt.Type, evt.StreamSequence, data))
	limit := MaxRunSSEEventBytes
	if evt.Type == "snapshot" {
		limit = MaxRunSSESnapshotBytes
	}
	if len(wire) > limit {
		return nil, fmt.Errorf("run_stream_event_exceeds_size_limit")
	}
	return wire, nil
}
