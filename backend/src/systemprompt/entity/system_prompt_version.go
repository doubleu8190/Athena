package entity

import (
	"time"
)

// SystemPromptVersion 对应 system_prompt_versions 表。
type SystemPromptVersion struct {
	ID                    string    `gorm:"column:id;primaryKey;type:varchar(128)"`
	Kind                  string    `gorm:"column:kind;type:varchar(16);not null"`
	Content               string    `gorm:"column:content;type:text;not null"`
	CreatedBy             *string   `gorm:"column:created_by;type:varchar(128)"`
	CreatedAt             time.Time `gorm:"column:created_at;type:timestamptz;not null"`
	RestoredFromVersionID *string   `gorm:"column:restored_from_version_id;type:varchar(128)"`
}

func (SystemPromptVersion) TableName() string { return "system_prompt_versions" }
