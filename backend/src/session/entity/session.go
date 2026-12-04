package entity

import (
	"time"
)

// Session 对应 sessions 表。
type Session struct {
	ID                  string     `gorm:"column:id;primaryKey;type:varchar(64)"`
	OwnerID             string     `gorm:"column:owner_id;type:varchar(128);not null"`
	Title               *string    `gorm:"column:title;type:varchar(120)"`
	ProjectID           *string    `gorm:"column:project_id;type:varchar(64)"`
	LastMessageSequence int64      `gorm:"column:last_message_sequence;not null;default:0"`
	CreatedAt           time.Time  `gorm:"column:created_at;type:timestamptz;not null"`
	UpdatedAt           time.Time  `gorm:"column:updated_at;type:timestamptz;not null"`
	DeletedTime         *time.Time `gorm:"column:deleted_time;type:timestamptz"`
}

func (Session) TableName() string { return "sessions" }
