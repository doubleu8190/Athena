package entity

// LLMDefaultModelProfile 对应 llm_default_model_profile 表。
type LLMDefaultModelProfile struct {
	SingletonID int    `gorm:"column:singleton_id;primaryKey;autoIncrement"`
	ProfileID   string `gorm:"column:profile_id;type:varchar(64);not null"`
}

func (LLMDefaultModelProfile) TableName() string { return "llm_default_model_profile" }
