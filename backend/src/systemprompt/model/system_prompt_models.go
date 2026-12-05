package model

import (
	"time"

	"athena-golang/src/systemprompt/entity"
)

const MaxSystemPromptContentCharacters = 100000

type SystemPromptSaveRequest struct {
	Content                  *string `json:"content"`
	ExpectedCurrentVersionID string  `json:"expected_current_version_id"`
}

type SystemPromptRestoreRequest struct {
	SourceVersionID          string `json:"source_version_id"`
	ExpectedCurrentVersionID string `json:"expected_current_version_id"`
}

type SystemPromptVersionResponse struct {
	ID                    string    `json:"id"`
	Kind                  string    `json:"kind"`
	Content               string    `json:"content"`
	CreatedBy             *string   `json:"created_by"`
	CreatedAt             time.Time `json:"created_at"`
	RestoredFromVersionID *string   `json:"restored_from_version_id"`
}

func VersionResponseFromEntity(e *entity.SystemPromptVersionEntity) SystemPromptVersionResponse {
	return SystemPromptVersionResponse{
		ID:                    e.ID,
		Kind:                  e.Kind,
		Content:               e.Content,
		CreatedBy:             e.CreatedBy,
		CreatedAt:             e.CreatedAt,
		RestoredFromVersionID: e.RestoredFromVersionID,
	}
}

type SystemPromptVersionSummary struct {
	ID                    string    `json:"id"`
	Kind                  string    `json:"kind"`
	CreatedBy             *string   `json:"created_by"`
	CreatedAt             time.Time `json:"created_at"`
	RestoredFromVersionID *string   `json:"restored_from_version_id"`
}

func VersionSummaryFromEntity(e *entity.SystemPromptVersionEntity) SystemPromptVersionSummary {
	return SystemPromptVersionSummary{
		ID:                    e.ID,
		Kind:                  e.Kind,
		CreatedBy:             e.CreatedBy,
		CreatedAt:             e.CreatedAt,
		RestoredFromVersionID: e.RestoredFromVersionID,
	}
}

type SystemPromptVersionListResponse struct {
	Items    []SystemPromptVersionSummary `json:"items"`
	Page     int                          `json:"page"`
	PageSize int                          `json:"page_size"`
	Total    int64                        `json:"total"`
}
