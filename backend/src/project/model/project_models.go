package model

import (
	"encoding/json"
	"time"

	"athena-golang/src/project/entity"
	"athena-golang/src/web"
)

type ProjectCreateRequest struct {
	Name            *string  `json:"name"`
	Description     *string  `json:"description"`
	Instructions    *string  `json:"instructions"`
	DefaultSkillIDs []string `json:"default_skill_ids"`
}

type ProjectUpdateRequest struct {
	HasName            bool
	Name               *string
	HasDescription     bool
	Description        *string
	HasInstructions    bool
	Instructions       *string
	HasDefaultSkillIDs bool
	DefaultSkillIDs    []string
}

func (r *ProjectUpdateRequest) HasAnyField() bool {
	return r.HasName || r.HasDescription || r.HasInstructions || r.HasDefaultSkillIDs
}

func ParseProjectUpdateRequest(raw []byte) (*ProjectUpdateRequest, error) {
	var m map[string]json.RawMessage
	if err := json.Unmarshal(raw, &m); err != nil || m == nil {
		return nil, web.ErrUnprocessable("project_update_invalid")
	}
	req := &ProjectUpdateRequest{}
	for k, v := range m {
		switch k {
		case "name":
			req.HasName = true
			if string(v) != "null" {
				var s string
				if err := json.Unmarshal(v, &s); err != nil {
					return nil, web.ErrUnprocessable("project_name_invalid")
				}
				req.Name = &s
			}
		case "description":
			req.HasDescription = true
			if string(v) != "null" {
				var s string
				if err := json.Unmarshal(v, &s); err != nil {
					return nil, web.ErrUnprocessable("project_description_invalid")
				}
				req.Description = &s
			}
		case "instructions":
			req.HasInstructions = true
			if string(v) != "null" {
				var s string
				if err := json.Unmarshal(v, &s); err != nil {
					return nil, web.ErrUnprocessable("project_instructions_invalid")
				}
				req.Instructions = &s
			}
		case "default_skill_ids":
			req.HasDefaultSkillIDs = true
			if string(v) != "null" {
				var list []string
				if err := json.Unmarshal(v, &list); err != nil {
					return nil, web.ErrUnprocessable("project_default_skill_ids_invalid")
				}
				req.DefaultSkillIDs = list
			}
		default:
			return nil, web.ErrUnprocessable("project_update_invalid")
		}
	}
	return req, nil
}

type ProjectResponse struct {
	ID              string    `json:"id"`
	Name            string    `json:"name"`
	Description     *string   `json:"description"`
	Instructions    *string   `json:"instructions"`
	DefaultSkillIDs []string  `json:"default_skill_ids"`
	CreatedAt       time.Time `json:"created_at"`
	UpdatedAt       time.Time `json:"updated_at"`
}

func ProjectResponseFromEntity(e *entity.ProjectEntity) ProjectResponse {
	skills := []string(e.DefaultSkillIDs)
	if skills == nil {
		skills = []string{}
	}
	return ProjectResponse{
		ID:              e.ID,
		Name:            e.Name,
		Description:     e.Description,
		Instructions:    e.Instructions,
		DefaultSkillIDs: skills,
		CreatedAt:       e.CreatedAt,
		UpdatedAt:       e.UpdatedAt,
	}
}

type ProjectListResponse struct {
	Items    []ProjectResponse `json:"items"`
	Total    int64             `json:"total"`
	Page     int               `json:"page"`
	PageSize int               `json:"page_size"`
}
