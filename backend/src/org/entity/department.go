package entity

import (
	"time"
)

// Department 对应 departments 表。
type Department struct {
	ID         string     `gorm:"column:id;primaryKey;type:varchar(64)"`
	ExternalID string     `gorm:"column:external_id;type:varchar(128);not null"`
	ParentID   *string    `gorm:"column:parent_id;type:varchar(64)"`
	Name       string     `gorm:"column:name;type:varchar(120);not null"`
	Path       string     `gorm:"column:path;type:varchar(2048);not null"`
	OrderIndex int        `gorm:"column:order_index;not null;default:0"`
	Status     string     `gorm:"column:status;type:varchar(16);not null;default:'active'"`
	SyncedAt   *time.Time `gorm:"column:synced_at;type:timestamptz"`
	CreatedAt  time.Time  `gorm:"column:created_at;type:timestamptz;not null"`
	UpdatedAt  time.Time  `gorm:"column:updated_at;type:timestamptz;not null"`
}

func (Department) TableName() string { return "departments" }
