package entity

import (
	"athena-golang/src/common"
	"time"
)

// Subagent 对应 subagents 表。
type Subagent struct {
	ID                string         `gorm:"column:id;primaryKey;type:varchar(64)"`
	Slug              string         `gorm:"column:slug;type:varchar(64);not null"`
	Name              string         `gorm:"column:name;type:varchar(100);not null"`
	Description       string         `gorm:"column:description;type:varchar(1000);not null"`
	SystemPrompt      string         `gorm:"column:system_prompt;type:text;not null"`
	ModelProfileID    *string        `gorm:"column:model_profile_id;type:varchar(64)"`
	AllowedToolIDs    common.JSONRaw `gorm:"column:allowed_tool_ids;type:jsonb;not null;default:'[]'"`
	Enabled           bool           `gorm:"column:enabled;not null;default:true"`
	VisibilityScope   string         `gorm:"column:visibility_scope;type:varchar(16);not null;default:'company'"`
	OwnerDepartmentID *string        `gorm:"column:owner_department_id;type:varchar(64)"`
	MaxLLMRequests    *int           `gorm:"column:max_llm_requests"`
	TimeoutSeconds    *int           `gorm:"column:timeout_seconds"`
	Version           int            `gorm:"column:version;not null;default:1"`
	CreatedBy         *string        `gorm:"column:created_by;type:varchar(128)"`
	DeletedAt         *time.Time     `gorm:"column:deleted_at;type:timestamptz"`
	CreatedAt         time.Time      `gorm:"column:created_at;type:timestamptz;not null"`
	UpdatedAt         time.Time      `gorm:"column:updated_at;type:timestamptz;not null"`
}

func (Subagent) TableName() string { return "subagents" }
