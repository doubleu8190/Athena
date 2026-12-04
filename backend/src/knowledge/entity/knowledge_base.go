package entity

import (
	"time"
)

// KnowledgeBase 对应 knowledge_bases 表。
type KnowledgeBase struct {
	ID                string     `gorm:"column:id;primaryKey;type:varchar(64)"`
	OwnerID           string     `gorm:"column:owner_id;type:varchar(128);not null"`
	Name              string     `gorm:"column:name;type:varchar(120);not null"`
	Description       *string    `gorm:"column:description;type:varchar(500)"`
	VisibilityScope   string     `gorm:"column:visibility_scope;type:varchar(16);not null;default:'personal'"`
	OwnerDepartmentID *string    `gorm:"column:owner_department_id;type:varchar(64)"`
	CreatedAt         time.Time  `gorm:"column:created_at;type:timestamptz;not null"`
	UpdatedAt         time.Time  `gorm:"column:updated_at;type:timestamptz;not null"`
	DeletedTime       *time.Time `gorm:"column:deleted_time;type:timestamptz"`
}

func (KnowledgeBase) TableName() string { return "knowledge_bases" }
