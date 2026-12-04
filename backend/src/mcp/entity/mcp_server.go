package entity

import (
	"athena-golang/src/common"
	"time"
)

// MCPServer 对应 mcp_servers 表。
type MCPServer struct {
	ID                string         `gorm:"column:id;primaryKey;type:varchar(64)"`
	Name              string         `gorm:"column:name;type:varchar(120);not null"`
	Transport         string         `gorm:"column:transport;type:varchar(32);not null"`
	ConfigJSON        common.JSONMap `gorm:"column:config_json;type:jsonb;not null"`
	SecretsCiphertext []byte         `gorm:"column:secrets_ciphertext;type:bytea"`
	SecretsNonce      []byte         `gorm:"column:secrets_nonce;type:bytea"`
	KeyVersion        *int           `gorm:"column:key_version"`
	ConfigVersion     int            `gorm:"column:config_version;not null;default:1"`
	Enabled           bool           `gorm:"column:enabled;not null;default:true"`
	VisibilityScope   string         `gorm:"column:visibility_scope;type:varchar(16);not null;default:'company'"`
	OwnerDepartmentID *string        `gorm:"column:owner_department_id;type:varchar(64)"`
	CreatedBy         *string        `gorm:"column:created_by;type:varchar(128)"`
	DeletedAt         *time.Time     `gorm:"column:deleted_at;type:timestamptz"`
	CreatedAt         time.Time      `gorm:"column:created_at;type:timestamptz;not null"`
	UpdatedAt         time.Time      `gorm:"column:updated_at;type:timestamptz;not null"`
	ToolsDiscoveredAt *time.Time     `gorm:"column:tools_discovered_at;type:timestamptz"`
}

func (MCPServer) TableName() string { return "mcp_servers" }
