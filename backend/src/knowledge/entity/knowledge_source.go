package entity

import (
	"time"
)

// KnowledgeSource 对应 knowledge_sources 表。
type KnowledgeSource struct {
	ID         string    `gorm:"column:id;primaryKey;type:varchar(64)"`
	OwnerID    string    `gorm:"column:owner_id;type:varchar(128);not null"`
	StorageKey string    `gorm:"column:storage_key;type:varchar(256);not null"`
	Filename   string    `gorm:"column:filename;type:varchar(255);not null"`
	MediaType  string    `gorm:"column:media_type;type:varchar(128);not null"`
	SizeBytes  int       `gorm:"column:size_bytes;not null"`
	SHA256     string    `gorm:"column:sha256;type:varchar(64);not null"`
	CreatedAt  time.Time `gorm:"column:created_at;type:timestamptz;not null"`
}

func (KnowledgeSource) TableName() string { return "knowledge_sources" }
