package entity

import "time"

type SessionEntity struct {
	ID                  string     `gorm:"column:id;primaryKey"`
	OwnerID             string     `gorm:"column:owner_id"`
	Title               *string    `gorm:"column:title"`
	ProjectID           *string    `gorm:"column:project_id"`
	LastMessageSequence int64      `gorm:"column:last_message_sequence"`
	CreatedAt           time.Time  `gorm:"column:created_at"`
	UpdatedAt           time.Time  `gorm:"column:updated_at"`
	DeletedTime         *time.Time `gorm:"column:deleted_time"`
}

func (SessionEntity) TableName() string { return "sessions" }
