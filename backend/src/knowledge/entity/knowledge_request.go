package entity

import (
	"time"
)

// KnowledgeRequest 对应 knowledge_requests 表。
type KnowledgeRequest struct {
	OwnerID     string    `gorm:"column:owner_id;primaryKey;type:varchar(128)"`
	Operation   string    `gorm:"column:operation;primaryKey;type:varchar(16)"`
	RequestKey  string    `gorm:"column:request_key;primaryKey;type:varchar(128)"`
	RequestHash string    `gorm:"column:request_hash;type:varchar(64);not null"`
	DocumentID  string    `gorm:"column:document_id;type:varchar(64);not null"`
	VersionID   string    `gorm:"column:version_id;type:varchar(64);not null"`
	CreatedAt   time.Time `gorm:"column:created_at;type:timestamptz;not null"`
}

func (KnowledgeRequest) TableName() string { return "knowledge_requests" }
