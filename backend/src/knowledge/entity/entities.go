package entity

import (
	"time"

	accmodel "athena-golang/src/access/model"
	"athena-golang/src/config/typehandler"
)

type KnowledgeBaseEntity struct {
	ID                string     `gorm:"column:id;primaryKey"`
	OwnerID           string     `gorm:"column:owner_id"`
	Name              string     `gorm:"column:name"`
	Description       *string    `gorm:"column:description"`
	VisibilityScope   string     `gorm:"column:visibility_scope"`
	OwnerDepartmentID *string    `gorm:"column:owner_department_id"`
	CreatedAt         time.Time  `gorm:"column:created_at"`
	UpdatedAt         time.Time  `gorm:"column:updated_at"`
	DeletedTime       *time.Time `gorm:"column:deleted_time"`
}

func (KnowledgeBaseEntity) TableName() string { return "knowledge_bases" }

func (e *KnowledgeBaseEntity) ToAccessTarget() accmodel.ResourceAccessTarget {
	dept := ""
	if e.OwnerDepartmentID != nil {
		dept = *e.OwnerDepartmentID
	}
	return accmodel.ResourceAccessTarget{
		ResourceType:      accmodel.ResourceTypeKnowledgeBase,
		ResourceID:        e.ID,
		VisibilityScope:   accmodel.VisibilityScope(e.VisibilityScope),
		OwnerID:           e.OwnerID,
		OwnerDepartmentID: dept,
	}
}

type KnowledgeDocumentEntity struct {
	ID               string     `gorm:"column:id;primaryKey"`
	OwnerID          string     `gorm:"column:owner_id"`
	KnowledgeBaseID  string     `gorm:"column:knowledge_base_id"`
	Title            string     `gorm:"column:title"`
	ActiveVersionID  *string    `gorm:"column:active_version_id"`
	PendingVersionID *string    `gorm:"column:pending_version_id"`
	CreatedAt        time.Time  `gorm:"column:created_at"`
	UpdatedAt        time.Time  `gorm:"column:updated_at"`
	DeletedTime      *time.Time `gorm:"column:deleted_time"`
}

func (KnowledgeDocumentEntity) TableName() string { return "knowledge_documents" }

type KnowledgeDocumentVersionEntity struct {
	ID          string             `gorm:"column:id;primaryKey"`
	DocumentID  string             `gorm:"column:document_id"`
	OwnerID     string             `gorm:"column:owner_id"`
	SourceID    *string            `gorm:"column:source_id"`
	SourceText  *string            `gorm:"column:source_text"`
	ContentHash string             `gorm:"column:content_hash"`
	ProfileID   string             `gorm:"column:profile_id"`
	State       string             `gorm:"column:state"`
	ErrorCode   *string            `gorm:"column:error_code"`
	Warnings    typehandler.JSONList `gorm:"column:warnings;type:jsonb"`
	ChunkCount  int                `gorm:"column:chunk_count"`
	CreatedAt   time.Time          `gorm:"column:created_at"`
	CompletedAt *time.Time         `gorm:"column:completed_at"`
}

func (KnowledgeDocumentVersionEntity) TableName() string { return "knowledge_document_versions" }

type KnowledgeSourceEntity struct {
	ID         string    `gorm:"column:id;primaryKey"`
	OwnerID    string    `gorm:"column:owner_id"`
	StorageKey string    `gorm:"column:storage_key"`
	Filename   string    `gorm:"column:filename"`
	MediaType  string    `gorm:"column:media_type"`
	SizeBytes  int64     `gorm:"column:size_bytes"`
	SHA256     string    `gorm:"column:sha256"`
	CreatedAt  time.Time `gorm:"column:created_at"`
}

func (KnowledgeSourceEntity) TableName() string { return "knowledge_sources" }

type KnowledgeChunkEntity struct {
	ID         string               `gorm:"column:id;primaryKey"`
	DocumentID string               `gorm:"column:document_id"`
	VersionID  string               `gorm:"column:version_id"`
	Ordinal    int                  `gorm:"column:ordinal"`
	Content    string               `gorm:"column:content"`
	Locator    typehandler.JSONMap  `gorm:"column:locator;type:jsonb"`
	TokenCount int                  `gorm:"column:token_count"`
	Embedding  typehandler.PgVector `gorm:"column:embedding;type:vector"`
}

func (KnowledgeChunkEntity) TableName() string { return "knowledge_chunks" }

type KnowledgeJobEntity struct {
	ID            string     `gorm:"column:id;primaryKey"`
	OwnerID       string     `gorm:"column:owner_id"`
	Kind          string     `gorm:"column:kind"`
	TargetID      string     `gorm:"column:target_id"`
	State         string     `gorm:"column:state"`
	Attempt       int        `gorm:"column:attempt"`
	LeaseUntil    *time.Time `gorm:"column:lease_until"`
	FencingToken  int        `gorm:"column:fencing_token"`
	NextAttemptAt time.Time  `gorm:"column:next_attempt_at"`
	ErrorCode     *string    `gorm:"column:error_code"`
	CreatedAt     time.Time  `gorm:"column:created_at"`
	UpdatedAt     time.Time  `gorm:"column:updated_at"`
}

func (KnowledgeJobEntity) TableName() string { return "knowledge_jobs" }

type KnowledgeRequestEntity struct {
	OwnerID     string    `gorm:"column:owner_id;primaryKey"`
	Operation   string    `gorm:"column:operation;primaryKey"`
	RequestKey  string    `gorm:"column:request_key;primaryKey"`
	RequestHash string    `gorm:"column:request_hash"`
	DocumentID  string    `gorm:"column:document_id"`
	VersionID   string    `gorm:"column:version_id"`
	CreatedAt   time.Time `gorm:"column:created_at"`
}

func (KnowledgeRequestEntity) TableName() string { return "knowledge_requests" }

type ProjectKnowledgeBaseEntity struct {
	ProjectID       string    `gorm:"column:project_id;primaryKey"`
	KnowledgeBaseID string    `gorm:"column:knowledge_base_id;primaryKey"`
	OwnerID         string    `gorm:"column:owner_id"`
	CreatedAt       time.Time `gorm:"column:created_at"`
}

func (ProjectKnowledgeBaseEntity) TableName() string { return "project_knowledge_bases" }
