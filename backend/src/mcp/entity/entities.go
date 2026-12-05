package entity

import (
	"time"

	accmodel "athena-golang/src/access/model"
	"athena-golang/src/config/typehandler"
)

type McpServerEntity struct {
	ID                string              `gorm:"column:id;primaryKey"`
	Name              string              `gorm:"column:name"`
	Transport         string              `gorm:"column:transport"`
	ConfigJSON        typehandler.JSONMap `gorm:"column:config_json;type:jsonb"`
	SecretsCiphertext []byte              `gorm:"column:secrets_ciphertext"`
	SecretsNonce      []byte              `gorm:"column:secrets_nonce"`
	KeyVersion        *int                `gorm:"column:key_version"`
	ConfigVersion     int                 `gorm:"column:config_version"`
	Enabled           bool                `gorm:"column:enabled"`
	VisibilityScope   string              `gorm:"column:visibility_scope"`
	OwnerDepartmentID *string             `gorm:"column:owner_department_id"`
	CreatedBy         *string             `gorm:"column:created_by"`
	DeletedAt         *time.Time          `gorm:"column:deleted_at"`
	CreatedAt         time.Time           `gorm:"column:created_at"`
	UpdatedAt         time.Time           `gorm:"column:updated_at"`
	ToolsDiscoveredAt *time.Time          `gorm:"column:tools_discovered_at"`
}

func (McpServerEntity) TableName() string { return "mcp_servers" }

func (e *McpServerEntity) ToAccessTarget() accmodel.ResourceAccessTarget {
	dept := ""
	if e.OwnerDepartmentID != nil {
		dept = *e.OwnerDepartmentID
	}
	return accmodel.ResourceAccessTarget{
		ResourceType:      accmodel.ResourceTypeMCPServer,
		ResourceID:        e.ID,
		VisibilityScope:   accmodel.VisibilityScope(e.VisibilityScope),
		OwnerDepartmentID: dept,
	}
}

type McpToolEntity struct {
	ID                      string              `gorm:"column:id;primaryKey"`
	ServerID                string              `gorm:"column:server_id"`
	RemoteName              string              `gorm:"column:remote_name"`
	ModelName               string              `gorm:"column:model_name"`
	Description             string              `gorm:"column:description"`
	InputSchemaJSON         typehandler.JSONMap `gorm:"column:input_schema_json;type:jsonb"`
	RequiresApproval        bool                `gorm:"column:requires_approval"`
	DisplayName             *string             `gorm:"column:display_name"`
	ApprovalSummaryTemplate *string             `gorm:"column:approval_summary_template"`
	ParameterLabelsJSON     typehandler.JSONMap `gorm:"column:parameter_labels_json;type:jsonb"`
	ResultLabelsJSON        typehandler.JSONMap `gorm:"column:result_labels_json;type:jsonb"`
	CreatedAt               time.Time           `gorm:"column:created_at"`
}

func (McpToolEntity) TableName() string { return "mcp_tools" }
