package model

import (
	"time"

	accmodel "athena-golang/src/access/model"
	"athena-golang/src/skill/entity"
)

const (
	SkillLoadToolID         = "builtin_skill_load"
	SkillReadResourceToolID = "builtin_skill_read_resource"
	SkillExecuteToolID      = "builtin_skill_execute"
)

type VisibilityGrantDTO struct {
	TargetType            string `json:"target_type"`
	TargetID              string `json:"target_id"`
	IncludeSubdepartments bool   `json:"include_subdepartments"`
}

type SkillMarkdownParseResponse struct {
	Slug        string   `json:"slug"`
	Name        string   `json:"name"`
	Description string   `json:"description"`
	Guide       string   `json:"guide"`
	Warnings    []string `json:"warnings"`
}

type SkillPersonalCreateRequest struct {
	Slug          string  `json:"slug"`
	Name          string  `json:"name"`
	Description   string  `json:"description"`
	Guide         string  `json:"guide"`
	StarterPrompt *string `json:"starter_prompt"`
}

type SkillPersonalVersionRequest struct {
	Name             string  `json:"name"`
	Description      string  `json:"description"`
	Guide            string  `json:"guide"`
	Label            *string `json:"label"`
	ExpectedRevision int     `json:"expected_revision"`
}

type SkillPersonalToggleRequest struct {
	Enabled          *bool   `json:"enabled"`
	StarterPrompt    *string `json:"starter_prompt"`
	ExpectedRevision int     `json:"expected_revision"`
}

type AdminSkillMarkdownCreateRequest struct {
	Slug              string               `json:"slug"`
	Name              string               `json:"name"`
	Description       string               `json:"description"`
	Guide             string               `json:"guide"`
	Label             *string              `json:"label"`
	Scope             string               `json:"scope"`
	OwnerDepartmentID *string              `json:"owner_department_id"`
	VisibilityGrants  []VisibilityGrantDTO `json:"visibility_grants"`
	StarterPrompt     *string              `json:"starter_prompt"`
	Enabled           *bool                `json:"enabled"`
	Featured          bool                 `json:"featured"`
}

type AdminSkillMarkdownVersionRequest struct {
	Name             string  `json:"name"`
	Description      string  `json:"description"`
	Guide            string  `json:"guide"`
	Label            *string `json:"label"`
	Activate         *bool   `json:"activate"`
	ExpectedRevision int     `json:"expected_revision"`
}

type SkillConfigurationRequest struct {
	Enabled                *bool                `json:"enabled"`
	ScriptRequiresApproval *bool                `json:"script_requires_approval"`
	CurrentVersionID       *string              `json:"current_version_id"`
	Featured               *bool                `json:"featured"`
	StarterPrompt          *string              `json:"starter_prompt"`
	Scope                  *string              `json:"scope"`
	OwnerDepartmentID      *string              `json:"owner_department_id"`
	VisibilityGrants       []VisibilityGrantDTO `json:"visibility_grants"`
	ExpectedRevision       int                  `json:"expected_revision"`
}

type SkillVersionResponse struct {
	ID                     string         `json:"id"`
	SkillID                string         `json:"skill_id"`
	Ordinal                int            `json:"ordinal"`
	Label                  *string        `json:"label"`
	Guide                  string         `json:"guide"`
	Manifest               map[string]any `json:"manifest"`
	Slug                   string         `json:"slug"`
	Name                   string         `json:"name"`
	Description            string         `json:"description"`
	Scripts                []any          `json:"scripts"`
	Files                  []any          `json:"files"`
	Dependencies           []string       `json:"dependencies"`
	PackageSHA256          *string        `json:"package_sha256"`
	DependencyRequirements []string       `json:"dependency_requirements"`
	DependencyCheck        map[string]any `json:"dependency_check"`
	CreatedBy              *string        `json:"created_by"`
	CreatedAt              time.Time      `json:"created_at"`
}

func SkillVersionResponseFromEntity(v *entity.SkillVersionEntity) SkillVersionResponse {
	if v == nil {
		return SkillVersionResponse{}
	}
	reqs := []string(v.DependencyRequirements)
	if reqs == nil {
		reqs = []string{}
	}
	slug, _ := v.Manifest["slug"].(string)
	name, _ := v.Manifest["name"].(string)
	description, _ := v.Manifest["description"].(string)
	scripts, _ := v.Manifest["scripts"].([]any)
	if scripts == nil {
		scripts = []any{}
	}
	files, _ := v.Manifest["files"].([]any)
	if files == nil {
		files = []any{}
	}
	return SkillVersionResponse{
		ID:   v.ID,
		Slug: slug, Name: name, Description: description, Scripts: scripts, Files: files, Dependencies: reqs,
		SkillID:                v.SkillID,
		Ordinal:                v.Ordinal,
		Label:                  v.Label,
		Guide:                  v.Guide,
		Manifest:               map[string]any(v.Manifest),
		PackageSHA256:          v.PackageSHA256,
		DependencyRequirements: reqs,
		DependencyCheck:        map[string]any(v.DependencyCheck),
		CreatedBy:              v.CreatedBy,
		CreatedAt:              v.CreatedAt,
	}
}

type SkillVersionListResponse struct {
	Items    []SkillVersionResponse `json:"items"`
	Total    int64                  `json:"total"`
	Page     int                    `json:"page"`
	PageSize int                    `json:"page_size"`
}

type SkillSummaryResponse struct {
	ID                     string                     `json:"id"`
	Slug                   string                     `json:"slug"`
	Name                   string                     `json:"name"`
	Description            string                     `json:"description"`
	Scope                  string                     `json:"scope"`
	OwnerID                *string                    `json:"owner_id"`
	OwnerDepartmentID      *string                    `json:"owner_department_id"`
	VisibilityGrants       []accmodel.VisibilityGrant `json:"visibility_grants"`
	CurrentVersionID       *string                    `json:"current_version_id"`
	CurrentVersionLabel    *string                    `json:"current_version_label"`
	HasScripts             bool                       `json:"has_scripts"`
	DependencyCheck        map[string]any             `json:"dependency_check"`
	Enabled                bool                       `json:"enabled"`
	ScriptRequiresApproval bool                       `json:"script_requires_approval"`
	Format                 string                     `json:"format"`
	Featured               bool                       `json:"featured"`
	StarterPrompt          *string                    `json:"starter_prompt"`
	Revision               int                        `json:"revision"`
	CreatedAt              time.Time                  `json:"created_at"`
	UpdatedAt              time.Time                  `json:"updated_at"`
}

type SkillAdminDetailsResponse struct {
	SkillSummaryResponse
	CurrentVersion *SkillVersionResponse  `json:"current_version"`
	Versions       []SkillVersionResponse `json:"versions"`
}

type SkillListResponse struct {
	Items []SkillSummaryResponse `json:"items"`
}

type SkillExecutionResponse struct {
	ID               string     `json:"id"`
	RunID            string     `json:"run_id"`
	SessionID        string     `json:"session_id"`
	ToolCallRecordID string     `json:"tool_call_record_id"`
	SkillID          string     `json:"skill_id"`
	SkillVersionID   string     `json:"skill_version_id"`
	ScriptPath       string     `json:"script_path"`
	InputFileIDs     []string   `json:"input_file_ids"`
	ParametersSHA256 string     `json:"parameters_sha256"`
	PythonVersion    *string    `json:"python_version"`
	Status           string     `json:"status"`
	LogTruncated     bool       `json:"log_truncated"`
	ErrorCode        *string    `json:"error_code"`
	ResultArtifacts  []any      `json:"result_artifacts"`
	CreatedAt        time.Time  `json:"created_at"`
	FinishedAt       *time.Time `json:"finished_at"`
}

func SkillExecutionResponseFromEntity(e *entity.SkillExecutionEntity) SkillExecutionResponse {
	inputs := []string(e.InputFileIDs)
	if inputs == nil {
		inputs = []string{}
	}
	arts := []any(e.ResultArtifacts)
	if arts == nil {
		arts = []any{}
	}
	return SkillExecutionResponse{
		ID:               e.ID,
		RunID:            e.RunID,
		SessionID:        e.SessionID,
		ToolCallRecordID: e.ToolCallRecordID,
		SkillID:          e.SkillID,
		SkillVersionID:   e.SkillVersionID,
		ScriptPath:       e.ScriptPath,
		InputFileIDs:     inputs,
		ParametersSHA256: e.ParametersSHA256,
		PythonVersion:    e.PythonVersion,
		Status:           e.Status,
		LogTruncated:     e.LogTruncated,
		ErrorCode:        e.ErrorCode,
		ResultArtifacts:  arts,
		CreatedAt:        e.CreatedAt,
		FinishedAt:       e.FinishedAt,
	}
}
