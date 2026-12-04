package entity

import (
	"athena-golang/src/common"
	"github.com/pgvector/pgvector-go"
)

// KnowledgeChunk 对应 knowledge_chunks 表。
type KnowledgeChunk struct {
	ID             string           `gorm:"column:id;primaryKey;type:varchar(64)"`
	DocumentID     string           `gorm:"column:document_id;type:varchar(64);not null"`
	VersionID      string           `gorm:"column:version_id;type:varchar(64);not null"`
	Ordinal        int              `gorm:"column:ordinal;not null"`
	Content        string           `gorm:"column:content;type:text;not null"`
	Locator        common.JSONMap   `gorm:"column:locator;type:jsonb;not null"`
	TokenCount     int              `gorm:"column:token_count;not null"`
	SearchDocument string           `gorm:"column:search_document;type:tsvector;not null"`
	Embedding      *pgvector.Vector `gorm:"column:embedding;type:vector(1024)"`
}

func (KnowledgeChunk) TableName() string { return "knowledge_chunks" }
