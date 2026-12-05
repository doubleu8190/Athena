package model

import (
	"regexp"
	"time"

	accmodel "athena-golang/src/access/model"
	"athena-golang/src/subagent/entity"
)

const (
	MaxSubagentNameLength           = 100
	MaxSubagentDescriptionLength    = 500
	MaxSubagentSystemPromptLength   = 32000
	MaxSubagentModelProfileIDLength = 64
	MaxSubagentToolIDLength         = 128
	MaxSubagentAllowedTools         = 64
	MinSubagentMaxLlmRequests       = 1
	MaxSubagentMaxLlmRequests       = 30
	MinSubagentTimeoutSeconds       = 10
	MaxSubagentTimeoutSeconds       = 600
)

var SubagentSlugPattern = regexp.MustCompile(`^[a-z0-9][a-z0-9_-]{1,63}$`)

var ReservedSubagentSlugs = map[string]bool{
	"default": true, "main": true, "system": true, "admin": true, "all": true,
}

var ForbiddenToolIDs = map[string]bool{
	"builtin_dispatch_subagents": true,
	"dispatch_subagents":         true,
}

type VisibilityGrantDTO struct {
	TargetType            string `json:"target_type"`
	TargetID              string `json:"target_id"`
	IncludeSubdepartments bool   `json:"include_subdepartments"`
}

type SubagentCreateRequest struct {
	Slug              string               `json:"slug"`
	Name              string               `json:"name"`
	Description       string               `json:"description"`
	SystemPrompt      string               `json:"system_prompt"`
	ModelProfileID    *string              `json:"model_profile_id"`
	AllowedToolIDs    []string             `json:"allowed_tool_ids"`
	Enabled           *bool                `json:"enabled"`
	VisibilityScope   string               `json:"visibility_scope"`
	OwnerDepartmentID *string              `json:"owner_department_id"`
	VisibilityGrants  []VisibilityGrantDTO `json:"visibility_grants"`
	MaxLlmRequests    *int                 `json:"max_llm_requests"`
	TimeoutSeconds    *int                 `json:"timeout_seconds"`
}

type SubagentUpdateRequest struct {
	Version           *int                 `json:"version"`
	Slug              *string              `json:"slug"`
	Name              *string              `json:"name"`
	Description       *string              `json:"description"`
	SystemPrompt      *string              `json:"system_prompt"`
	ModelProfileID    *string              `json:"model_profile_id"`
	AllowedToolIDs    []string             `json:"allowed_tool_ids"`
	VisibilityScope   *string              `json:"visibility_scope"`
	OwnerDepartmentID *string              `json:"owner_department_id"`
	VisibilityGrants  []VisibilityGrantDTO `json:"visibility_grants"`
	MaxLlmRequests    *int                 `json:"max_llm_requests"`
	TimeoutSeconds    *int                 `json:"timeout_seconds"`
}

type SubagentEnabledRequest struct {
	Enabled *bool `json:"enabled"`
}

type SubagentResponse struct {
	ID                string                     `json:"id"`
	Slug              string                     `json:"slug"`
	Name              string                     `json:"name"`
	Description       string                     `json:"description"`
	SystemPrompt      string                     `json:"system_prompt"`
	ModelProfileID    *string                    `json:"model_profile_id"`
	AllowedToolIDs    []string                   `json:"allowed_tool_ids"`
	Enabled           bool                       `json:"enabled"`
	VisibilityScope   string                     `json:"visibility_scope"`
	OwnerDepartmentID *string                    `json:"owner_department_id"`
	VisibilityGrants  []accmodel.VisibilityGrant `json:"visibility_grants"`
	MaxLlmRequests    *int                       `json:"max_llm_requests"`
	TimeoutSeconds    *int                       `json:"timeout_seconds"`
	Version           int                        `json:"version"`
	CreatedBy         *string                    `json:"created_by"`
	CreatedAt         time.Time                  `json:"created_at"`
	UpdatedAt         time.Time                  `json:"updated_at"`
}

func SubagentResponseFromEntity(e *entity.SubagentEntity, grants []accmodel.VisibilityGrant) SubagentResponse {
	if grants == nil {
		grants = []accmodel.VisibilityGrant{}
	}
	tools := []string(e.AllowedToolIDs)
	if tools == nil {
		tools = []string{}
	}
	return SubagentResponse{
		ID:                e.ID,
		Slug:              e.Slug,
		Name:              e.Name,
		Description:       e.Description,
		SystemPrompt:      e.SystemPrompt,
		ModelProfileID:    e.ModelProfileID,
		AllowedToolIDs:    tools,
		Enabled:           e.Enabled,
		VisibilityScope:   e.VisibilityScope,
		OwnerDepartmentID: e.OwnerDepartmentID,
		VisibilityGrants:  grants,
		MaxLlmRequests:    e.MaxLlmRequests,
		TimeoutSeconds:    e.TimeoutSeconds,
		Version:           e.Version,
		CreatedBy:         e.CreatedBy,
		CreatedAt:         e.CreatedAt,
		UpdatedAt:         e.UpdatedAt,
	}
}

type SubagentListResponse struct {
	Items  []SubagentResponse `json:"items"`
	Total  int                `json:"total"`
	Offset int                `json:"offset"`
	Limit  int                `json:"limit"`
}

type AvailableToolItemResponse struct {
	ToolID           string  `json:"tool_id"`
	Name             string  `json:"name"`
	Description      string  `json:"description"`
	Source           string  `json:"source"`
	RequiresApproval bool    `json:"requires_approval"`
	ServerID         *string `json:"server_id"`
	ServerName       *string `json:"server_name"`
}

type AvailableToolGroupResponse struct {
	GroupKey   string                      `json:"group_key"`
	GroupLabel string                      `json:"group_label"`
	Items      []AvailableToolItemResponse `json:"items"`
}

type SubagentAvailableToolsResponse struct {
	Groups []AvailableToolGroupResponse `json:"groups"`
}
