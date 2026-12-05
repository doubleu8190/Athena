package model

import "time"

type ToolMetadataPatch struct {
	RequiresApproval        *bool          `json:"requires_approval"`
	DisplayName             *string        `json:"display_name"`
	ApprovalSummaryTemplate *string        `json:"approval_summary_template"`
	ParameterLabels         map[string]any `json:"parameter_labels"`
	ResultLabels            map[string]any `json:"result_labels"`
}

type ToolBatchApprovalRequest struct {
	ToolIDs          []string `json:"tool_ids"`
	RequiresApproval bool     `json:"requires_approval"`
}

type AdminToolResponse struct {
	ID                      string         `json:"tool_id"`
	ServerID                string         `json:"server_id"`
	ServerName              string         `json:"server_name"`
	RemoteName              string         `json:"remote_name"`
	ModelName               string         `json:"model_name"`
	Description             string         `json:"description"`
	InputSchema             map[string]any `json:"input_schema"`
	RequiresApproval        bool           `json:"requires_approval"`
	DisplayName             *string        `json:"display_name"`
	ApprovalSummaryTemplate *string        `json:"approval_summary_template"`
	ParameterLabels         map[string]any `json:"parameter_labels"`
	ResultLabels            map[string]any `json:"result_labels"`
	CreatedAt               time.Time      `json:"created_at"`
}

type AdminToolListResponse struct {
	Items    []AdminToolResponse `json:"items"`
	Total    int                 `json:"total"`
	Page     int                 `json:"page"`
	PageSize int                 `json:"page_size"`
}

type AdminToolBatchApprovalResponse struct {
	UpdatedCount int `json:"updated_count"`
}

type PublicToolResponse struct {
	ID               string         `json:"id"`
	Name             string         `json:"name"`
	DisplayName      *string        `json:"display_name"`
	Description      string         `json:"description"`
	Source           string         `json:"source"`
	RequiresApproval bool           `json:"requires_approval"`
	InputSchema      map[string]any `json:"input_schema"`
}

type PublicToolListResponse struct {
	Items []PublicToolResponse `json:"items"`
}
