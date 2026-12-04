package entity

import (
	"time"
)

// ProjectKnowledgeBase 对应 project_knowledge_bases 表。
type ProjectKnowledgeBase struct {
	ProjectID       string    `gorm:"column:project_id;primaryKey;type:varchar(64)"`
	KnowledgeBaseID string    `gorm:"column:knowledge_base_id;primaryKey;type:varchar(64)"`
	OwnerID         string    `gorm:"column:owner_id;type:varchar(128);not null"`
	CreatedAt       time.Time `gorm:"column:created_at;type:timestamptz;not null"`
}

func (ProjectKnowledgeBase) TableName() string { return "project_knowledge_bases" }
