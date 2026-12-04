package entity

import (
	"athena-golang/src/common"
	"time"
)

// MCPTool 对应 mcp_tools 表（含 0002 迁移新增的 result_labels_json）。
type MCPTool struct {
	ID                      string         `gorm:"column:id;primaryKey;type:varchar(64)"`
	ServerID                string         `gorm:"column:server_id;type:varchar(64);not null"`
	RemoteName              string         `gorm:"column:remote_name;type:varchar(256);not null"`
	ModelName               string         `gorm:"column:model_name;type:varchar(128);not null"`
	Description             string         `gorm:"column:description;type:varchar(8192);not null"`
	InputSchemaJSON         common.JSONMap `gorm:"column:input_schema_json;type:jsonb;not null"`
	RequiresApproval        bool           `gorm:"column:requires_approval;not null;default:false"`
	DisplayName             *string        `gorm:"column:display_name;type:varchar(120)"`
	ApprovalSummaryTemplate *string        `gorm:"column:approval_summary_template;type:varchar(500)"`
	ParameterLabelsJSON     common.JSONMap `gorm:"column:parameter_labels_json;type:jsonb;not null;default:'{}'"`
	ResultLabelsJSON        common.JSONMap `gorm:"column:result_labels_json;type:jsonb;not null;default:'{}'"`
	CreatedAt               time.Time      `gorm:"column:created_at;type:timestamptz;not null"`
}

func (MCPTool) TableName() string { return "mcp_tools" }
