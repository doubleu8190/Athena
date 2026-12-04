package entity

import (
	"time"
)

// UserWorkProfile 对应 user_work_profiles 表。
type UserWorkProfile struct {
	UserID             string    `gorm:"column:user_id;primaryKey;type:varchar(128)"`
	CustomInstructions string    `gorm:"column:custom_instructions;type:text;not null;default:''"`
	MemoryEnabled      bool      `gorm:"column:memory_enabled;not null;default:true"`
	UpdatedAt          time.Time `gorm:"column:updated_at;type:timestamptz;not null"`
}

func (UserWorkProfile) TableName() string { return "user_work_profiles" }
