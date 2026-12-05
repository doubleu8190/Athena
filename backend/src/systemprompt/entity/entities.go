package entity

import "time"

type SystemPromptSettingEntity struct {
	Kind             string `gorm:"column:kind;primaryKey"`
	CurrentVersionID string `gorm:"column:current_version_id"`
}

func (SystemPromptSettingEntity) TableName() string { return "system_prompt_settings" }

type SystemPromptVersionEntity struct {
	ID                    string    `gorm:"column:id;primaryKey"`
	Kind                  string    `gorm:"column:kind"`
	Content               string    `gorm:"column:content"`
	CreatedBy             *string   `gorm:"column:created_by"`
	CreatedAt             time.Time `gorm:"column:created_at"`
	RestoredFromVersionID *string   `gorm:"column:restored_from_version_id"`
}

func (SystemPromptVersionEntity) TableName() string { return "system_prompt_versions" }
