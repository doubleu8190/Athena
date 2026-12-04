package entity

import (
	"time"
)

// UserMemory 对应 user_memories 表。
type UserMemory struct {
	ID        string    `gorm:"column:id;primaryKey;type:varchar(64)"`
	UserID    string    `gorm:"column:user_id;type:varchar(128);not null"`
	Content   string    `gorm:"column:content;type:varchar(500);not null"`
	Source    string    `gorm:"column:source;type:varchar(32);not null"`
	CreatedAt time.Time `gorm:"column:created_at;type:timestamptz;not null"`
	UpdatedAt time.Time `gorm:"column:updated_at;type:timestamptz;not null"`
}

func (UserMemory) TableName() string { return "user_memories" }
