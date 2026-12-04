package entity

import (
	"time"
)

// KnowledgeDocument 对应 knowledge_documents 表。
type KnowledgeDocument struct {
	ID               string     `gorm:"column:id;primaryKey;type:varchar(64)"`
	OwnerID          string     `gorm:"column:owner_id;type:varchar(128);not null"`
	KnowledgeBaseID  string     `gorm:"column:knowledge_base_id;type:varchar(64);not null"`
	Title            string     `gorm:"column:title;type:varchar(255);not null"`
	ActiveVersionID  *string    `gorm:"column:active_version_id;type:varchar(64)"`
	PendingVersionID *string    `gorm:"column:pending_version_id;type:varchar(64)"`
	CreatedAt        time.Time  `gorm:"column:created_at;type:timestamptz;not null"`
	UpdatedAt        time.Time  `gorm:"column:updated_at;type:timestamptz;not null"`
	DeletedTime      *time.Time `gorm:"column:deleted_time;type:timestamptz"`
}

func (KnowledgeDocument) TableName() string { return "knowledge_documents" }
