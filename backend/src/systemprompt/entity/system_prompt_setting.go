package entity

// SystemPromptSetting 对应 system_prompt_settings 表。
type SystemPromptSetting struct {
	Kind             string `gorm:"column:kind;primaryKey;type:varchar(16)"`
	CurrentVersionID string `gorm:"column:current_version_id;type:varchar(128);not null"`
}

func (SystemPromptSetting) TableName() string { return "system_prompt_settings" }
