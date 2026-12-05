package model

import (
	"time"

	"athena-golang/src/run/entity"
)

type RunSubmitRequest struct {
	Content          string   `json:"content"`
	Text             string   `json:"text"`
	Parts            []any    `json:"parts"`
	ModelProfileID   *string  `json:"model_profile_id"`
	InputFileIDs     []string `json:"input_file_ids"`
	KnowledgeBaseIDs []string `json:"knowledge_base_ids"`
	SkillIDs         []string `json:"skill_ids"`
	ClientMessageID  *string  `json:"client_message_id"`
	RequestID        *string  `json:"request_id"`
}

type RunRetryRequest struct {
	RequestID      *string `json:"request_id"`
	ConfirmUnknown bool    `json:"confirm_unknown"`
	ModelProfileID *string `json:"model_profile_id"`
}

type RunToolApprovalRequest struct {
	Decision             string  `json:"decision"` // approve | reject (also accepts approved | rejected)
	Reason               *string `json:"reason"`
	ExpectedScriptSHA256 *string `json:"expected_script_sha256"`
	RequestID            *string `json:"request_id"`
}

type RunAnswerRequest struct {
	Answer    string  `json:"answer"`
	RequestID *string `json:"request_id"`
}

type FormattedToolArgumentResponse struct {
	Key   string `json:"key"`
	Label string `json:"label"`
	Value string `json:"value"`
}

type SafeSandboxApprovalProjectionResponse struct {
	Runtime      string   `json:"runtime"`
	Script       string   `json:"script"`
	ScriptSHA256 string   `json:"script_sha256"`
	LineCount    int      `json:"line_count"`
	CharCount    int      `json:"char_count"`
	InputFileIDs []string `json:"input_file_ids"`
	Purpose      *string  `json:"purpose"`
	CanApprove   bool     `json:"can_approve"`
}

type RunPendingToolApprovalResponse struct {
	CallID                string                                 `json:"call_id"`
	BatchMessageID        string                                 `json:"batch_message_id"`
	ModelName             string                                 `json:"model_name"`
	DisplayName           *string                                `json:"display_name"`
	ToolKind              *string                                `json:"tool_kind"`
	Ordinal               int64                                  `json:"ordinal"`
	RequestedAt           *time.Time                             `json:"requested_at"`
	ApprovalSummary       *string                                `json:"approval_summary"`
	FormattedArguments    []FormattedToolArgumentResponse        `json:"formatted_arguments"`
	HiddenArgumentCount   int                                    `json:"hidden_argument_count"`
	SafeSkillProjection   map[string]any                         `json:"safe_skill_projection"`
	SafeSandboxProjection *SafeSandboxApprovalProjectionResponse `json:"safe_sandbox_projection"`
}

type RunResponse struct {
	ID                       string                           `json:"id"`
	SessionID                string                           `json:"session_id"`
	Status                   string                           `json:"status"`
	TriggerMsgID             *string                          `json:"trigger_message_id"`
	AssistantMessageID       *string                          `json:"assistant_message_id"`
	ContextCutoffSequence    *int64                           `json:"context_cutoff_sequence"`
	Depth                    int                              `json:"depth"`
	ModelConfigVersionID     *string                          `json:"model_config_version_id"`
	ModelSnapshot            map[string]any                   `json:"model_snapshot"`
	ReportMessageID          *string                          `json:"report_message_id"`
	SafeErrorCode            *string                          `json:"safe_error_code"`
	Usage                    map[string]any                   `json:"usage"`
	EventSequence            int64                            `json:"event_sequence"`
	ExecutionEpoch           int64                            `json:"execution_epoch"`
	HasReasoning             bool                             `json:"has_reasoning"`
	InputFileIDs             []string                         `json:"input_file_ids"`
	KnowledgeBaseIDs         []string                         `json:"knowledge_base_ids"`
	InputInteractions        []any                            `json:"input_interactions"`
	PendingApprovals         []RunPendingToolApprovalResponse `json:"pending_approvals"`
	PendingInput             any                              `json:"pending_input"`
	PendingSubagentApprovals []any                            `json:"pending_subagent_approvals"`
	PendingSubagentInputs    []any                            `json:"pending_subagent_inputs"`
	SubagentTasks            []any                            `json:"subagent_tasks"`
	ParentRunID              *string                          `json:"parent_run_id"`
	RootRunID                *string                          `json:"root_run_id"`
	ParentToolCallID         *string                          `json:"parent_tool_call_id"`
	RetryOfRunID             *string                          `json:"retry_of_run_id"`
	RetryWarning             *string                          `json:"retry_warning"`
	Replayed                 bool                             `json:"replayed"`
	QueuedAt                 *time.Time                       `json:"queued_at"`
	FirstStartedAt           *time.Time                       `json:"first_started_at"`
	CreatedAt                time.Time                        `json:"created_at"`
	UpdatedAt                time.Time                        `json:"updated_at"`
	FinishedAt               *time.Time                       `json:"finished_at"`
}

func RunResponseFromEntity(e *entity.RunEntity) RunResponse {
	inputFiles := []string(e.InputFileIDs)
	if inputFiles == nil {
		inputFiles = []string{}
	}
	kbIDs := []string(e.KnowledgeBaseIDs)
	if kbIDs == nil {
		kbIDs = []string{}
	}
	usage := map[string]any(e.Usage)
	if usage == nil {
		usage = map[string]any{}
	}
	return RunResponse{
		ID:                       e.ID,
		SessionID:                e.SessionID,
		Status:                   e.Status,
		TriggerMsgID:             e.TriggerMessageID,
		AssistantMessageID:       e.ReportMessageID,
		ContextCutoffSequence:    e.ContextCutoffSequence,
		Depth:                    e.Depth,
		ModelConfigVersionID:     e.ModelConfigVersionID,
		ModelSnapshot:            map[string]any(e.ModelSnapshotJSON),
		ReportMessageID:          e.ReportMessageID,
		SafeErrorCode:            e.SafeErrorCode,
		Usage:                    usage,
		EventSequence:            e.EventSequence,
		ExecutionEpoch:           e.ExecutionEpoch,
		HasReasoning:             e.HasReasoning,
		InputFileIDs:             inputFiles,
		KnowledgeBaseIDs:         kbIDs,
		InputInteractions:        []any{},
		PendingApprovals:         []RunPendingToolApprovalResponse{},
		PendingInput:             nil,
		PendingSubagentApprovals: []any{},
		PendingSubagentInputs:    []any{},
		SubagentTasks:            []any{},
		ParentRunID:              e.ParentRunID,
		RootRunID:                e.RootRunID,
		ParentToolCallID:         e.ParentToolCallID,
		RetryOfRunID:             e.RetryOfRunID,
		QueuedAt:                 e.QueuedAt,
		FirstStartedAt:           e.FirstStartedAt,
		CreatedAt:                e.CreatedAt,
		UpdatedAt:                e.UpdatedAt,
		FinishedAt:               e.FinishedAt,
	}
}

type RunListResponse struct {
	Items      []RunResponse `json:"items"`
	NextCursor *string       `json:"next_cursor"`
}

type RunEventResponse struct {
	ID        string         `json:"id"`
	RunID     string         `json:"run_id"`
	Sequence  int64          `json:"sequence"`
	Type      string         `json:"type"`
	Payload   map[string]any `json:"payload"`
	CreatedAt time.Time      `json:"created_at"`
}

func RunEventResponseFromEntity(e *entity.RunEventEntity) RunEventResponse {
	return RunEventResponse{
		ID:        e.ID,
		RunID:     e.RunID,
		Sequence:  e.Sequence,
		Type:      e.Type,
		Payload:   map[string]any(e.Payload),
		CreatedAt: e.CreatedAt,
	}
}

type RunEventListResponse struct {
	Items []RunEventResponse `json:"items"`
}

type RunToolCallResponse struct {
	ID                  string                          `json:"id"`
	RunID               string                          `json:"run_id"`
	ToolCallID          string                          `json:"tool_call_id"`
	Ordinal             int64                           `json:"ordinal"`
	RoundNo             int64                           `json:"round_no"`
	ToolID              string                          `json:"tool_id"`
	ToolKind            string                          `json:"tool_kind"`
	ModelName           string                          `json:"model_name"`
	DisplayName         *string                         `json:"display_name"`
	Status              string                          `json:"status"`
	RequiresApproval    bool                            `json:"requires_approval"`
	ApprovalDecision    *string                         `json:"approval_decision"`
	SafeErrorCode       *string                         `json:"safe_error_code"`
	Outcome             map[string]any                  `json:"outcome"`
	FormattedArguments  []FormattedToolArgumentResponse `json:"formatted_arguments"`
	HiddenArgumentCount int                             `json:"hidden_argument_count"`
	Truncated           bool                            `json:"truncated"`
	DurationMs          *int64                          `json:"duration_ms"`
	StartedAt           *time.Time                      `json:"started_at"`
	FinishedAt          *time.Time                      `json:"finished_at"`
}

func RunToolCallResponseFromEntity(e *entity.RunToolCallEntity) RunToolCallResponse {
	var dur *int64
	if e.StartedAt != nil && e.FinishedAt != nil {
		ms := e.FinishedAt.Sub(*e.StartedAt).Milliseconds()
		dur = &ms
	}
	return RunToolCallResponse{
		ID:                  e.ID,
		RunID:               e.RunID,
		ToolCallID:          e.ToolCallID,
		Ordinal:             e.Ordinal,
		RoundNo:             e.Round,
		ToolID:              e.ToolID,
		ToolKind:            e.ToolKind,
		ModelName:           e.ModelName,
		Status:              e.Status,
		RequiresApproval:    e.RequiresApproval,
		ApprovalDecision:    e.ApprovalDecision,
		SafeErrorCode:       e.SafeErrorCode,
		Outcome:             map[string]any(e.Outcome),
		FormattedArguments:  []FormattedToolArgumentResponse{},
		HiddenArgumentCount: 0,
		Truncated:           false,
		DurationMs:          dur,
		StartedAt:           e.StartedAt,
		FinishedAt:          e.FinishedAt,
	}
}

type RunToolCallListResponse struct {
	Items []RunToolCallResponse `json:"items"`
}

type ReasoningRoundItem struct {
	RoundNo int64  `json:"round_no"`
	Text    string `json:"text"`
}

type ReasoningPage struct {
	Items          []ReasoningRoundItem `json:"items"`
	NextAfterRound *int64               `json:"next_after_round"`
}
