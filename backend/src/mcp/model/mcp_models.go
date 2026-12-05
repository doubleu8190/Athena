package model

import (
	"maps"
	"sort"
	"time"

	accmodel "athena-golang/src/access/model"
	"athena-golang/src/mcp/entity"
)

const (
	MaxRemoteNameLength      = 128
	MaxToolDescriptionLength = 2000
	MaxToolSchemaBytes       = 64 * 1024
)

type McpServerConfig interface {
	TransportType() string
}

type StreamableHTTPConfig struct {
	URL string `json:"url"`
}

func (StreamableHTTPConfig) TransportType() string { return "streamable_http" }

type StdioConfig struct {
	Command string   `json:"command"`
	Args    []string `json:"args"`
	Cwd     string   `json:"cwd,omitempty"`
}

func (StdioConfig) TransportType() string { return "stdio" }

type DiscoveredMcpTool struct {
	RemoteName  string
	Description string
	InputSchema map[string]any
}

type VisibilityGrantDTO struct {
	TargetType            string `json:"target_type"`
	TargetID              string `json:"target_id"`
	IncludeSubdepartments bool   `json:"include_subdepartments"`
}

type McpServerCreateRequest struct {
	Name              string               `json:"name"`
	Transport         string               `json:"transport"`
	URL               *string              `json:"url"`
	Headers           map[string]string    `json:"headers"`
	Command           *string              `json:"command"`
	Args              []string             `json:"args"`
	Cwd               *string              `json:"cwd"`
	Env               map[string]string    `json:"env"`
	Enabled           *bool                `json:"enabled"`
	VisibilityScope   string               `json:"visibility_scope"`
	OwnerDepartmentID *string              `json:"owner_department_id"`
	VisibilityGrants  []VisibilityGrantDTO `json:"visibility_grants"`
}

type McpServerUpdateRequest struct {
	Name              *string              `json:"name"`
	URL               *string              `json:"url"`
	Headers           map[string]string    `json:"headers"`
	ClearSecrets      bool                 `json:"clear_secrets"`
	Command           *string              `json:"command"`
	Args              []string             `json:"args"`
	Cwd               *string              `json:"cwd"`
	Env               map[string]string    `json:"env"`
	VisibilityScope   *string              `json:"visibility_scope"`
	OwnerDepartmentID *string              `json:"owner_department_id"`
	VisibilityGrants  []VisibilityGrantDTO `json:"visibility_grants"`
}

type McpServerEnabledRequest struct {
	Enabled *bool `json:"enabled"`
}

type McpSecretMetadataResponse struct {
	Name     string `json:"name"`
	HasValue bool   `json:"has_value"`
}

type McpServerResponse struct {
	ID                string                      `json:"id"`
	Name              string                      `json:"name"`
	Transport         string                      `json:"transport"`
	Config            map[string]any              `json:"config"`
	Secrets           []McpSecretMetadataResponse `json:"secrets"`
	CreatedBy         *string                     `json:"created_by"`
	HasSecrets        bool                        `json:"has_secrets"`
	ConfigVersion     int                         `json:"config_version"`
	Enabled           bool                        `json:"enabled"`
	VisibilityScope   string                      `json:"visibility_scope"`
	OwnerDepartmentID *string                     `json:"owner_department_id"`
	VisibilityGrants  []accmodel.VisibilityGrant  `json:"visibility_grants"`
	ToolCount         int                         `json:"tool_count"`
	ToolsDiscoveredAt *time.Time                  `json:"tools_discovered_at"`
	CreatedAt         time.Time                   `json:"created_at"`
	UpdatedAt         time.Time                   `json:"updated_at"`
}

func McpServerResponseFromEntity(e *entity.McpServerEntity, grants []accmodel.VisibilityGrant, toolCount int, secrets map[string]string) McpServerResponse {
	if grants == nil {
		grants = []accmodel.VisibilityGrant{}
	}
	cfg := make(map[string]any, len(e.ConfigJSON)+1)
	maps.Copy(cfg, e.ConfigJSON)
	if e.Transport == "stdio" {
		switch args := cfg["args"].(type) {
		case []string:
			cfg["args"] = append([]string{}, args...)
		case []any:
			cfg["args"] = append([]any{}, args...)
		default:
			cfg["args"] = []string{}
		}
	}
	metadata := make([]McpSecretMetadataResponse, 0, len(secrets))
	for name, value := range secrets {
		metadata = append(metadata, McpSecretMetadataResponse{Name: name, HasValue: value != ""})
	}
	sort.Slice(metadata, func(i, j int) bool { return metadata[i].Name < metadata[j].Name })

	return McpServerResponse{
		ID:                e.ID,
		Name:              e.Name,
		Transport:         e.Transport,
		Config:            cfg,
		Secrets:           metadata,
		CreatedBy:         e.CreatedBy,
		HasSecrets:        len(e.SecretsCiphertext) > 0,
		ConfigVersion:     e.ConfigVersion,
		Enabled:           e.Enabled,
		VisibilityScope:   e.VisibilityScope,
		OwnerDepartmentID: e.OwnerDepartmentID,
		VisibilityGrants:  grants,
		ToolCount:         toolCount,
		ToolsDiscoveredAt: e.ToolsDiscoveredAt,
		CreatedAt:         e.CreatedAt,
		UpdatedAt:         e.UpdatedAt,
	}
}

type McpServerListResponse struct {
	Items    []McpServerResponse `json:"items"`
	Total    int                 `json:"total"`
	Page     int                 `json:"page"`
	PageSize int                 `json:"page_size"`
}

type McpToolResponse struct {
	ID                      string         `json:"id"`
	ServerID                string         `json:"server_id"`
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

func McpToolResponseFromEntity(e *entity.McpToolEntity) McpToolResponse {
	return McpToolResponse{
		ID:                      e.ID,
		ServerID:                e.ServerID,
		RemoteName:              e.RemoteName,
		ModelName:               e.ModelName,
		Description:             e.Description,
		InputSchema:             map[string]any(e.InputSchemaJSON),
		RequiresApproval:        e.RequiresApproval,
		DisplayName:             e.DisplayName,
		ApprovalSummaryTemplate: e.ApprovalSummaryTemplate,
		ParameterLabels:         map[string]any(e.ParameterLabelsJSON),
		ResultLabels:            map[string]any(e.ResultLabelsJSON),
		CreatedAt:               e.CreatedAt,
	}
}
