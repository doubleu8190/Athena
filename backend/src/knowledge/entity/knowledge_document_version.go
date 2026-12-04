package entity

import (
	"athena-golang/src/common"
	"time"
)

// KnowledgeDocumentVersion 对应 knowledge_document_versions 表。
type KnowledgeDocumentVersion struct {
	ID          string         `gorm:"column:id;primaryKey;type:varchar(64)"`
	DocumentID  string         `gorm:"column:document_id;type:varchar(64);not null"`
	OwnerID     string         `gorm:"column:owner_id;type:varchar(128);not null"`
	SourceID    *string        `gorm:"column:source_id;type:varchar(64)"`
	SourceText  *string        `gorm:"column:source_text;type:text"`
	ContentHash string         `gorm:"column:content_hash;type:varchar(64);not null"`
	ProfileID   string         `gorm:"column:profile_id;type:varchar(128);not null"`
	State       string         `gorm:"column:state;type:varchar(16);not null"`
	ErrorCode   *string        `gorm:"column:error_code;type:varchar(64)"`
	Warnings    common.JSONRaw `gorm:"column:warnings;type:jsonb;not null"`
	ChunkCount  int            `gorm:"column:chunk_count;not null"`
	CreatedAt   time.Time      `gorm:"column:created_at;type:timestamptz;not null"`
	CompletedAt *time.Time     `gorm:"column:completed_at;type:timestamptz"`
}

func (KnowledgeDocumentVersion) TableName() string { return "knowledge_document_versions" }
