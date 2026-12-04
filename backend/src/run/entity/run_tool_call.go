package entity

import (
	"athena-golang/src/common"
	"time"
)

// RunToolCall 对应 run_tool_calls 表。
type RunToolCall struct {
	ApprovedPayloadSHA256 *string        `gorm:"column:approved_payload_sha256;type:varchar(64)"`
	ID                    string         `gorm:"column:id;primaryKey;type:varchar(128)"`
	RunID                 string         `gorm:"column:run_id;type:varchar(128);not null"`
	SessionID             string         `gorm:"column:session_id;type:varchar(64);not null"`
	ToolCallID            string         `gorm:"column:tool_call_id;type:varchar(256);not null"`
	Ordinal               int64          `gorm:"column:ordinal;not null"`
	ToolID                *string        `gorm:"column:tool_id;type:varchar(64)"`
	ToolKind              *string        `gorm:"column:tool_kind;type:varchar(16)"`
	ModelName             string         `gorm:"column:model_name;type:varchar(256);not null"`
	ExecutionEpoch        int64          `gorm:"column:execution_epoch;not null"`
	Status                string         `gorm:"column:status;type:varchar(16);not null"`
	CallMessageID         string         `gorm:"column:call_message_id;type:varchar(64);not null"`
	ResultMessageID       *string        `gorm:"column:result_message_id;type:varchar(64)"`
	RequiresApproval      bool           `gorm:"column:requires_approval;not null;default:false"`
	RequestedAt           *time.Time     `gorm:"column:requested_at;type:timestamptz"`
	ApprovalDecision      *string        `gorm:"column:approval_decision;type:varchar(8)"`
	ApprovalDecidedAt     *time.Time     `gorm:"column:approval_decided_at;type:timestamptz"`
	StartedAt             *time.Time     `gorm:"column:started_at;type:timestamptz"`
	FinishedAt            *time.Time     `gorm:"column:finished_at;type:timestamptz"`
	SafeErrorCode         *string        `gorm:"column:safe_error_code;type:varchar(128)"`
	Outcome               common.JSONMap `gorm:"column:outcome;type:jsonb"`
	SafeSkillProjection   common.JSONMap `gorm:"column:safe_skill_projection;type:jsonb"`
	Round                 int64          `gorm:"column:round;not null;default:0"`
}

func (RunToolCall) TableName() string { return "run_tool_calls" }
