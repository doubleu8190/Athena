package model

import (
	"encoding/json"
	"time"

	"athena-golang/src/session/entity"
	"athena-golang/src/web"
)

type SessionCreateRequest struct {
	Title     *string `json:"title"`
	ProjectID *string `json:"project_id"`
}

type SessionUpdateRequest struct {
	HasTitle     bool
	Title        *string
	HasProjectID bool
	ProjectID    *string
}

func (r *SessionUpdateRequest) HasAnyField() bool {
	return r.HasTitle || r.HasProjectID
}

func ParseSessionUpdateRequest(raw []byte) (*SessionUpdateRequest, error) {
	var m map[string]json.RawMessage
	if err := json.Unmarshal(raw, &m); err != nil || m == nil {
		return nil, web.ErrUnprocessable("session_update_invalid")
	}
	req := &SessionUpdateRequest{}
	for k, v := range m {
		switch k {
		case "title":
			req.HasTitle = true
			if string(v) != "null" {
				var s string
				if err := json.Unmarshal(v, &s); err != nil {
					return nil, web.ErrUnprocessable("session_title_invalid")
				}
				req.Title = &s
			}
		case "project_id":
			req.HasProjectID = true
			if string(v) != "null" {
				var s string
				if err := json.Unmarshal(v, &s); err != nil {
					return nil, web.ErrUnprocessable("session_update_invalid")
				}
				req.ProjectID = &s
			}
		default:
			return nil, web.ErrUnprocessable("session_update_invalid")
		}
	}
	return req, nil
}

type SessionResponse struct {
	ID                  string    `json:"id"`
	Title               *string   `json:"title"`
	ProjectID           *string   `json:"project_id"`
	LastMessageSequence int64     `json:"last_message_sequence"`
	CreatedAt           time.Time `json:"created_at"`
	UpdatedAt           time.Time `json:"updated_at"`
}

func SessionResponseFromEntity(e *entity.SessionEntity) SessionResponse {
	return SessionResponse{
		ID:                  e.ID,
		Title:               e.Title,
		ProjectID:           e.ProjectID,
		LastMessageSequence: e.LastMessageSequence,
		CreatedAt:           e.CreatedAt,
		UpdatedAt:           e.UpdatedAt,
	}
}

type SessionListResponse struct {
	Items    []SessionResponse `json:"items"`
	Total    int64             `json:"total"`
	Page     int               `json:"page"`
	PageSize int               `json:"page_size"`
}
