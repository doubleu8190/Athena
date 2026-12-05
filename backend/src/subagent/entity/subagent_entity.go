package entity

import (
	"time"

	"athena-golang/src/config/typehandler"
)

type SubagentEntity struct {
	ID                string                 `gorm:"column:id;primaryKey"`
	Slug              string                 `gorm:"column:slug"`
	Name              string                 `gorm:"column:name"`
	Description       string                 `gorm:"column:description"`
	SystemPrompt      string                 `gorm:"column:system_prompt"`
	ModelProfileID    *string                `gorm:"column:model_profile_id"`
	AllowedToolIDs    typehandler.StringList `gorm:"column:allowed_tool_ids;type:jsonb"`
	Enabled           bool                   `gorm:"column:enabled"`
	VisibilityScope   string                 `gorm:"column:visibility_scope"`
	OwnerDepartmentID *string                `gorm:"column:owner_department_id"`
	MaxLlmRequests    *int                   `gorm:"column:max_llm_requests"`
	TimeoutSeconds    *int                   `gorm:"column:timeout_seconds"`
	Version           int                    `gorm:"column:version"`
	CreatedBy         *string                `gorm:"column:created_by"`
	DeletedAt         *time.Time             `gorm:"column:deleted_at"`
	CreatedAt         time.Time              `gorm:"column:created_at"`
	UpdatedAt         time.Time              `gorm:"column:updated_at"`
}

func (SubagentEntity) TableName() string { return "subagents" }
