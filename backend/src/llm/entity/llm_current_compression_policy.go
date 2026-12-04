package entity

// LLMCurrentCompressionPolicy 对应 llm_current_compression_policy 表。
type LLMCurrentCompressionPolicy struct {
	SingletonID     int    `gorm:"column:singleton_id;primaryKey;autoIncrement"`
	PolicyVersionID string `gorm:"column:policy_version_id;type:varchar(64);not null"`
}

func (LLMCurrentCompressionPolicy) TableName() string { return "llm_current_compression_policy" }
