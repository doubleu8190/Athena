package subagent

import (
	accessentity "athena-golang/src/access/entity"
	mcpentity "athena-golang/src/mcp/entity"
	subagententity "athena-golang/src/subagent/entity"
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"regexp"
	"strings"
	"time"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"

	"athena-golang/src/access/service"
	"athena-golang/src/common"
)

var (
	validSlugPattern = regexp.MustCompile(`^[a-z0-9][a-z0-9_-]{0,63}$`)
	reservedSlugs    = map[string]struct{}{
		"main": {}, "default": {}, "system": {}, "assistant": {}, "athena": {}, "admin": {},
	}
)

// SubagentDTO Subagent 配置响应。
type SubagentDTO struct {
	ID                string                        `json:"id"`
	Slug              string                        `json:"slug"`
	Name              string                        `json:"name"`
	Description       string                        `json:"description"`
	SystemPrompt      string                        `json:"system_prompt"`
	ModelProfileID    *string                       `json:"model_profile_id"`
	AllowedToolIDs    []string                      `json:"allowed_tool_ids"`
	Enabled           bool                          `json:"enabled"`
	VisibilityScope   string                        `json:"visibility_scope"`
	OwnerDepartmentID *string                       `json:"owner_department_id"`
	VisibilityGrants  []access.VisibilityGrantInput `json:"visibility_grants"`
	MaxLLMRequests    *int                          `json:"max_llm_requests"`
	TimeoutSeconds    *int                          `json:"timeout_seconds"`
	Version           int                           `json:"version"`
	CreatedAt         time.Time                     `json:"created_at"`
	UpdatedAt         time.Time                     `json:"updated_at"`
}

// AvailableToolGroupDTO 按 MCP Server 分组的可选工具目录。
type AvailableToolGroupDTO struct {
	ServerID   string              `json:"server_id"`
	ServerName string              `json:"server_name"`
	Tools      []AvailableToolItem `json:"tools"`
}

// AvailableToolItem 单个可选工具。
type AvailableToolItem struct {
	ID          string  `json:"id"`
	RemoteName  string  `json:"remote_name"`
	DisplayName *string `json:"display_name"`
	Description string  `json:"description"`
}

// CreateSubagentInput 创建 Subagent 入参。
type CreateSubagentInput struct {
	Slug              string                        `json:"slug" binding:"required"`
	Name              string                        `json:"name" binding:"required"`
	Description       string                        `json:"description"`
	SystemPrompt      string                        `json:"system_prompt" binding:"required"`
	ModelProfileID    *string                       `json:"model_profile_id"`
	AllowedToolIDs    []string                      `json:"allowed_tool_ids"`
	Enabled           *bool                         `json:"enabled"`
	VisibilityScope   string                        `json:"visibility_scope"`
	OwnerDepartmentID *string                       `json:"owner_department_id"`
	VisibilityGrants  []access.VisibilityGrantInput `json:"visibility_grants"`
	MaxLLMRequests    *int                          `json:"max_llm_requests"`
	TimeoutSeconds    *int                          `json:"timeout_seconds"`
}

// SubagentService Subagent 编排配置服务。
type SubagentService struct {
	db     *gorm.DB
	access *access.AccessPolicyService
}

// NewSubagentService 创建 Subagent 服务。
func NewSubagentService(db *gorm.DB, accessSvc *access.AccessPolicyService) *SubagentService {
	return &SubagentService{db: db, access: accessSvc}
}

// ValidateSlug 校验 Subagent slug 合法性与保留字冲突。
func ValidateSlug(raw string) (string, error) {
	slug := strings.TrimSpace(raw)
	if !validSlugPattern.MatchString(slug) {
		return "", common.NewDomainError(http.StatusUnprocessableEntity, "subagent_slug_invalid")
	}
	if _, reserved := reservedSlugs[slug]; reserved {
		return "", common.NewDomainError(http.StatusUnprocessableEntity, "subagent_slug_reserved")
	}
	return slug, nil
}

func (s *SubagentService) toDTO(ctx context.Context, m subagententity.Subagent) (*SubagentDTO, error) {
	var toolIDs []string
	if len(m.AllowedToolIDs) > 0 {
		_ = json.Unmarshal(m.AllowedToolIDs, &toolIDs)
	}
	if toolIDs == nil {
		toolIDs = []string{}
	}
	var grantRows []accessentity.ResourceVisibilityGrant
	if err := s.db.WithContext(ctx).
		Where("resource_type = ? AND resource_id = ?", string(access.ResourceSubagent), m.ID).
		Find(&grantRows).Error; err != nil {
		return nil, err
	}
	grants := make([]access.VisibilityGrantInput, 0, len(grantRows))
	for _, r := range grantRows {
		grants = append(grants, access.VisibilityGrantInput{
			TargetType:            access.GrantTargetType(r.TargetType),
			TargetID:              r.TargetID,
			IncludeSubdepartments: r.IncludeSubdepartments,
		})
	}
	return &SubagentDTO{
		ID:                m.ID,
		Slug:              m.Slug,
		Name:              m.Name,
		Description:       m.Description,
		SystemPrompt:      m.SystemPrompt,
		ModelProfileID:    m.ModelProfileID,
		AllowedToolIDs:    toolIDs,
		Enabled:           m.Enabled,
		VisibilityScope:   m.VisibilityScope,
		OwnerDepartmentID: m.OwnerDepartmentID,
		VisibilityGrants:  grants,
		MaxLLMRequests:    m.MaxLLMRequests,
		TimeoutSeconds:    m.TimeoutSeconds,
		Version:           m.Version,
		CreatedAt:         m.CreatedAt,
		UpdatedAt:         m.UpdatedAt,
	}, nil
}

// ListSubagents 分页列出 Subagent 配置。
func (s *SubagentService) ListSubagents(ctx context.Context, offset, limit int, enabled *bool) ([]SubagentDTO, int64, error) {
	if limit < 1 || limit > 100 {
		limit = 20
	}
	q := s.db.WithContext(ctx).Model(&subagententity.Subagent{}).Where("deleted_at IS NULL")
	if enabled != nil {
		q = q.Where("enabled = ?", *enabled)
	}
	var total int64
	if err := q.Count(&total).Error; err != nil {
		return nil, 0, err
	}
	var rows []subagententity.Subagent
	if err := q.Order("created_at DESC, id DESC").Offset(offset).Limit(limit).Find(&rows).Error; err != nil {
		return nil, 0, err
	}
	out := make([]SubagentDTO, 0, len(rows))
	for _, r := range rows {
		dto, err := s.toDTO(ctx, r)
		if err != nil {
			return nil, 0, err
		}
		out = append(out, *dto)
	}
	return out, total, nil
}

// ListAvailableTools 返回按 MCP Server 分组的可选工具目录。
func (s *SubagentService) ListAvailableTools(ctx context.Context) ([]AvailableToolGroupDTO, error) {
	var servers []mcpentity.MCPServer
	if err := s.db.WithContext(ctx).Where("deleted_at IS NULL AND enabled = true").Order("name ASC").Find(&servers).Error; err != nil {
		return nil, err
	}
	groups := make([]AvailableToolGroupDTO, 0, len(servers))
	for _, srv := range servers {
		var tools []mcpentity.MCPTool
		if err := s.db.WithContext(ctx).Where("server_id = ?", srv.ID).Order("remote_name ASC").Find(&tools).Error; err != nil {
			return nil, err
		}
		if len(tools) == 0 {
			continue
		}
		items := make([]AvailableToolItem, 0, len(tools))
		for _, t := range tools {
			items = append(items, AvailableToolItem{
				ID:          t.ID,
				RemoteName:  t.RemoteName,
				DisplayName: t.DisplayName,
				Description: t.Description,
			})
		}
		groups = append(groups, AvailableToolGroupDTO{
			ServerID:   srv.ID,
			ServerName: srv.Name,
			Tools:      items,
		})
	}
	return groups, nil
}

// CreateSubagent 创建新 Subagent 配置。
func (s *SubagentService) CreateSubagent(ctx context.Context, actorID string, in CreateSubagentInput) (*SubagentDTO, error) {
	slug, err := ValidateSlug(in.Slug)
	if err != nil {
		return nil, err
	}
	name := strings.TrimSpace(in.Name)
	prompt := strings.TrimSpace(in.SystemPrompt)
	if name == "" || prompt == "" {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "subagent_invalid")
	}

	scope := access.VisibilityScope(in.VisibilityScope)
	if scope == "" {
		scope = access.VisibilityCompany
	}
	normDept, normGrants, err := s.access.ValidateAndNormalizeVisibility(ctx, access.ResourceSubagent, scope, in.OwnerDepartmentID, in.VisibilityGrants)
	if err != nil {
		return nil, err
	}

	var dupCount int64
	if err := s.db.WithContext(ctx).Model(&subagententity.Subagent{}).Where("slug = ? AND deleted_at IS NULL", slug).Count(&dupCount).Error; err != nil {
		return nil, err
	}
	if dupCount > 0 {
		return nil, common.NewDomainError(http.StatusConflict, "subagent_slug_conflict")
	}

	toolIDs := in.AllowedToolIDs
	if toolIDs == nil {
		toolIDs = []string{}
	}
	toolJSON, _ := json.Marshal(toolIDs)
	enabled := true
	if in.Enabled != nil {
		enabled = *in.Enabled
	}

	now := common.NowUTC()
	row := subagententity.Subagent{
		ID:                common.NewID("sub"),
		Slug:              slug,
		Name:              name,
		Description:       strings.TrimSpace(in.Description),
		SystemPrompt:      prompt,
		ModelProfileID:    in.ModelProfileID,
		AllowedToolIDs:    common.JSONRaw(toolJSON),
		Enabled:           enabled,
		VisibilityScope:   string(scope),
		OwnerDepartmentID: normDept,
		MaxLLMRequests:    in.MaxLLMRequests,
		TimeoutSeconds:    in.TimeoutSeconds,
		Version:           1,
		CreatedBy:         &actorID,
		CreatedAt:         now,
		UpdatedAt:         now,
	}

	err = s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		if err := tx.Create(&row).Error; err != nil {
			return err
		}
		return s.access.ReplaceResourceGrants(ctx, tx, access.ResourceSubagent, row.ID, normGrants)
	})
	if err != nil {
		return nil, err
	}
	return s.toDTO(ctx, row)
}

// GetSubagent 读取单个 Subagent。
func (s *SubagentService) GetSubagent(ctx context.Context, id string) (*SubagentDTO, error) {
	var row subagententity.Subagent
	if err := s.db.WithContext(ctx).Where("id = ? AND deleted_at IS NULL", id).First(&row).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "subagent_not_found")
		}
		return nil, err
	}
	return s.toDTO(ctx, row)
}

// UpdateSubagent 按乐观锁版本部分更新 Subagent。
func (s *SubagentService) UpdateSubagent(ctx context.Context, id string, patch map[string]any) (*SubagentDTO, error) {
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var row subagententity.Subagent
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			Where("id = ? AND deleted_at IS NULL", id).
			First(&row).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "subagent_not_found")
			}
			return err
		}
		if evRaw, ok := patch["expected_version"]; ok && evRaw != nil {
			ev, ok := evRaw.(float64)
			if !ok || int(ev) != row.Version {
				return common.NewDomainError(http.StatusConflict, "subagent_version_conflict")
			}
		}
		updates := map[string]any{
			"version":    row.Version + 1,
			"updated_at": common.NowUTC(),
		}
		for _, k := range []string{"name", "description", "system_prompt", "model_profile_id", "enabled", "max_llm_requests", "timeout_seconds"} {
			if v, ok := patch[k]; ok {
				updates[k] = v
			}
		}
		if v, ok := patch["allowed_tool_ids"]; ok {
			b, err := json.Marshal(v)
			if err != nil {
				return common.NewDomainError(http.StatusUnprocessableEntity, "subagent_invalid")
			}
			updates["allowed_tool_ids"] = common.JSONRaw(b)
		}
		return tx.Model(&row).Updates(updates).Error
	})
	if err != nil {
		return nil, err
	}
	return s.GetSubagent(ctx, id)
}

// SetEnabled 切换启停状态。
func (s *SubagentService) SetEnabled(ctx context.Context, id string, enabled bool) (*SubagentDTO, error) {
	res := s.db.WithContext(ctx).Model(&subagententity.Subagent{}).
		Where("id = ? AND deleted_at IS NULL", id).
		Updates(map[string]any{
			"enabled":    enabled,
			"updated_at": common.NowUTC(),
		})
	if res.Error != nil {
		return nil, res.Error
	}
	if res.RowsAffected == 0 {
		return nil, common.NewDomainError(http.StatusNotFound, "subagent_not_found")
	}
	return s.GetSubagent(ctx, id)
}

// DeleteSubagent 幂等软删除。
func (s *SubagentService) DeleteSubagent(ctx context.Context, id string) error {
	now := common.NowUTC()
	var row subagententity.Subagent
	if err := s.db.WithContext(ctx).Where("id = ?", id).First(&row).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return common.NewDomainError(http.StatusNotFound, "subagent_not_found")
		}
		return err
	}
	if row.DeletedAt != nil {
		return nil
	}
	return s.db.WithContext(ctx).Model(&row).Updates(map[string]any{
		"deleted_at": now,
		"enabled":    false,
		"updated_at": now,
	}).Error
}
