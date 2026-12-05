package model

import (
	"time"

	accmodel "athena-golang/src/access/model"
	"athena-golang/src/knowledge/entity"
)

type VisibilityGrantDTO struct {
	TargetType            string `json:"target_type"`
	TargetID              string `json:"target_id"`
	IncludeSubdepartments bool   `json:"include_subdepartments"`
}

type KnowledgeBaseRequest struct {
	Name              string               `json:"name"`
	Description       *string              `json:"description"`
	VisibilityScope   string               `json:"visibility_scope"`
	OwnerDepartmentID *string              `json:"owner_department_id"`
	VisibilityGrants  []VisibilityGrantDTO `json:"visibility_grants"`
}

type KnowledgeBasePatchRequest struct {
	Name              *string              `json:"name"`
	Description       *string              `json:"description"`
	VisibilityScope   *string              `json:"visibility_scope"`
	OwnerDepartmentID *string              `json:"owner_department_id"`
	VisibilityGrants  []VisibilityGrantDTO `json:"visibility_grants"`
}

type KnowledgeBaseResponse struct {
	ID                string                     `json:"id"`
	OwnerID           string                     `json:"owner_id"`
	Name              string                     `json:"name"`
	Description       *string                    `json:"description"`
	VisibilityScope   string                     `json:"visibility_scope"`
	OwnerDepartmentID *string                    `json:"owner_department_id"`
	VisibilityGrants  []accmodel.VisibilityGrant `json:"visibility_grants"`
	CreatedAt         time.Time                  `json:"created_at"`
	UpdatedAt         time.Time                  `json:"updated_at"`
}

func KnowledgeBaseResponseFromEntity(e *entity.KnowledgeBaseEntity, grants []accmodel.VisibilityGrant) KnowledgeBaseResponse {
	if grants == nil {
		grants = []accmodel.VisibilityGrant{}
	}
	return KnowledgeBaseResponse{
		ID:                e.ID,
		OwnerID:           e.OwnerID,
		Name:              e.Name,
		Description:       e.Description,
		VisibilityScope:   e.VisibilityScope,
		OwnerDepartmentID: e.OwnerDepartmentID,
		VisibilityGrants:  grants,
		CreatedAt:         e.CreatedAt,
		UpdatedAt:         e.UpdatedAt,
	}
}

type KnowledgeBaseListResponse struct {
	Items    []KnowledgeBaseResponse `json:"items"`
	Total    int                     `json:"total"`
	Page     int                     `json:"page"`
	PageSize int                     `json:"page_size"`
}

type KnowledgeTextRequest struct {
	Title   string `json:"title"`
	Text    string `json:"text"`
	Content string `json:"content"`
}

func (r *KnowledgeTextRequest) ResolvedText() string {
	if r == nil {
		return ""
	}
	if r.Text != "" {
		return r.Text
	}
	return r.Content
}

type KnowledgeDocumentPatchRequest struct {
	Title string `json:"title"`
}

type KnowledgeVersionResponse struct {
	ID          string     `json:"id"`
	DocumentID  string     `json:"document_id"`
	State       string     `json:"state"`
	ErrorCode   *string    `json:"error_code"`
	ChunkCount  int        `json:"chunk_count"`
	Warnings    []any      `json:"warnings"`
	CreatedAt   time.Time  `json:"created_at"`
	CompletedAt *time.Time `json:"completed_at"`
}

func KnowledgeVersionResponseFromEntity(e *entity.KnowledgeDocumentVersionEntity) KnowledgeVersionResponse {
	w := []any(e.Warnings)
	if w == nil {
		w = []any{}
	}
	return KnowledgeVersionResponse{
		ID:          e.ID,
		DocumentID:  e.DocumentID,
		State:       e.State,
		ErrorCode:   e.ErrorCode,
		ChunkCount:  e.ChunkCount,
		Warnings:    w,
		CreatedAt:   e.CreatedAt,
		CompletedAt: e.CompletedAt,
	}
}

type KnowledgeDocumentResponse struct {
	ID               string                    `json:"id"`
	KnowledgeBaseID  string                    `json:"knowledge_base_id"`
	Title            string                    `json:"title"`
	ActiveVersionID  *string                   `json:"active_version_id"`
	PendingVersionID *string                   `json:"pending_version_id"`
	LatestVersion    *KnowledgeVersionResponse `json:"latest_version"`
	CreatedAt        time.Time                 `json:"created_at"`
	UpdatedAt        time.Time                 `json:"updated_at"`
}

func KnowledgeDocumentResponseFromEntity(e *entity.KnowledgeDocumentEntity, latest *entity.KnowledgeDocumentVersionEntity) KnowledgeDocumentResponse {
	var lv *KnowledgeVersionResponse
	if latest != nil {
		v := KnowledgeVersionResponseFromEntity(latest)
		lv = &v
	}
	return KnowledgeDocumentResponse{
		ID:               e.ID,
		KnowledgeBaseID:  e.KnowledgeBaseID,
		Title:            e.Title,
		ActiveVersionID:  e.ActiveVersionID,
		PendingVersionID: e.PendingVersionID,
		LatestVersion:    lv,
		CreatedAt:        e.CreatedAt,
		UpdatedAt:        e.UpdatedAt,
	}
}

type KnowledgeDocumentListResponse struct {
	Items    []KnowledgeDocumentResponse `json:"items"`
	Total    int64                       `json:"total"`
	Page     int                         `json:"page"`
	PageSize int                         `json:"page_size"`
}

type KnowledgeImportResponse struct {
	DocumentID string `json:"document_id"`
	VersionID  string `json:"version_id"`
	State      string `json:"state"`
	StatusURL  string `json:"status_url"`
}

type KnowledgeSearchRequest struct {
	Query            string   `json:"query"`
	TopK             *int     `json:"top_k"`
	Limit            *int     `json:"limit"`
	KnowledgeBaseIDs []string `json:"knowledge_base_ids"`
}

type KnowledgeSearchHit struct {
	ChunkID         string           `json:"chunk_id"`
	ChunkIDs        []string         `json:"chunk_ids"`
	KnowledgeBaseID string           `json:"knowledge_base_id"`
	DocumentID      string           `json:"document_id"`
	VersionID       string           `json:"version_id"`
	Title           string           `json:"title"`
	Text            string           `json:"text"`
	Locators        []map[string]any `json:"locators"`
	Channels        []string         `json:"channels"`
	ChunkIndex      int              `json:"chunk_index"`
	Score           float64          `json:"score"`
}

type KnowledgeSearchResponse struct {
	Hits            []KnowledgeSearchHit `json:"hits"`
	Channels        []string             `json:"channels"`
	DegradedReasons []string             `json:"degraded_reasons"`
}
