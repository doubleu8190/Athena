package tool

import (
	accessentity "athena-golang/src/access/entity"
	mcpentity "athena-golang/src/mcp/entity"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"regexp"
	"sort"
	"strings"
	"time"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"

	"athena-golang/src/access/service"
	"athena-golang/src/common"
	"athena-golang/src/mcp/client"
	"athena-golang/src/security/crypto"
)

var validModelToolName = regexp.MustCompile(`^[A-Za-z0-9_-]{1,64}$`)

// MCPSecretMetadataDTO MCP Server 脱敏凭据元数据（仅含名称与是否已配置）。
type MCPSecretMetadataDTO struct {
	Name     string `json:"name"`
	HasValue bool   `json:"has_value"`
}

// MCPServerDTO 管理员视角 MCP Server 安全响应（不含解密凭据）。
type MCPServerDTO struct {
	ID                string                        `json:"id"`
	Name              string                        `json:"name"`
	Transport         string                        `json:"transport"`
	Config            map[string]any                `json:"config"`
	Secrets           []MCPSecretMetadataDTO        `json:"secrets"`
	ConfigVersion     int                           `json:"config_version"`
	Enabled           bool                          `json:"enabled"`
	VisibilityScope   string                        `json:"visibility_scope"`
	OwnerDepartmentID *string                       `json:"owner_department_id"`
	VisibilityGrants  []access.VisibilityGrantInput `json:"visibility_grants"`
	HasSecrets        bool                          `json:"has_secrets"`
	CreatedBy         *string                       `json:"created_by"`
	ToolsDiscoveredAt *time.Time                    `json:"tools_discovered_at"`
	CreatedAt         time.Time                     `json:"created_at"`
	UpdatedAt         time.Time                     `json:"updated_at"`
}

// PublicToolDTO 普通用户可见的工具摘要。
type PublicToolDTO struct {
	ID          string         `json:"tool_id"`
	ServerID    string         `json:"server_id"`
	RemoteName  string         `json:"remote_name"`
	ModelName   string         `json:"model_name"`
	Description string         `json:"description"`
	DisplayName *string        `json:"display_name"`
	InputSchema map[string]any `json:"input_schema"`
}

// AdminToolDTO 管理员视角的工具完整治理配置。
type AdminToolDTO struct {
	ID                      string            `json:"tool_id"`
	ServerID                string            `json:"server_id"`
	RemoteName              string            `json:"remote_name"`
	ModelName               string            `json:"model_name"`
	Description             string            `json:"description"`
	InputSchema             map[string]any    `json:"input_schema"`
	RequiresApproval        bool              `json:"requires_approval"`
	DisplayName             *string           `json:"display_name"`
	ApprovalSummaryTemplate *string           `json:"approval_summary_template"`
	ParameterLabels         map[string]string `json:"parameter_labels"`
	ResultLabels            map[string]string `json:"result_labels"`
	CreatedAt               time.Time         `json:"created_at"`
}

// RegisterMCPInput 注册 MCP Server 入参。
type RegisterMCPInput struct {
	Name              string
	Transport         string
	Config            mcp.ServerConfig
	Secrets           map[string]string
	VisibilityScope   access.VisibilityScope
	OwnerDepartmentID *string
	VisibilityGrants  []access.VisibilityGrantInput
}

// PatchMCPInput 局部保密更新 MCP Server 入参。
type PatchMCPInput struct {
	ExpectedConfigVersion int
	Name                  *string
	ConfigPatch           map[string]any
	SecretsUpsert         map[string]string
	SecretsRemove         []string
	VisibilityScope       *access.VisibilityScope
	OwnerDepartmentID     *string
	OwnerDepartmentSet    bool
	VisibilityGrants      []access.VisibilityGrantInput
	VisibilityGrantsSet   bool
	Enabled               *bool
	Rediscover            bool
}

// ToolMetadataPatch 局部更新工具审批与业务展示配置。
type ToolMetadataPatch struct {
	RequiresApproval           *bool
	DisplayName                *string
	DisplayNameSet             bool
	ApprovalSummaryTemplate    *string
	ApprovalSummaryTemplateSet bool
	ParameterLabels            map[string]string
	ParameterLabelsSet         bool
	ResultLabels               map[string]string
	ResultLabelsSet            bool
}

// ToolManager 统一管理 MCP Server 与工具治理。
type ToolManager struct {
	db     *gorm.DB
	cipher *security.SecretCipher
	access *access.AccessPolicyService
	mcpCli *mcp.Client
}

// NewToolManager 创建 ToolManager。
func NewToolManager(db *gorm.DB, cipher *security.SecretCipher, accessSvc *access.AccessPolicyService, mcpCli *mcp.Client) *ToolManager {
	if mcpCli == nil {
		mcpCli = mcp.NewClient(nil)
	}
	return &ToolManager{
		db:     db,
		cipher: cipher,
		access: accessSvc,
		mcpCli: mcpCli,
	}
}

func secretPurposeForTransport(transport string) common.SecretPurpose {
	if transport == "http" {
		return common.SecretPurposeHTTPHeaders
	}
	return common.SecretPurposeStdioEnvironment
}

func configToMap(cfg mcp.ServerConfig) map[string]any {
	b, _ := json.Marshal(cfg)
	var m map[string]any
	_ = json.Unmarshal(b, &m)
	if m == nil {
		m = map[string]any{}
	}
	return m
}

func mapToConfig(m map[string]any) mcp.ServerConfig {
	b, _ := json.Marshal(m)
	var cfg mcp.ServerConfig
	_ = json.Unmarshal(b, &cfg)
	return cfg
}

func makeModelToolName(serverID, remoteName string, idx int) string {
	sanitized := regexp.MustCompile(`[^A-Za-z0-9_-]`).ReplaceAllString(remoteName, "_")
	candidate := fmt.Sprintf("mcp_%s_%s", serverID, sanitized)
	if len(candidate) > 64 {
		candidate = candidate[:64]
	}
	if !validModelToolName.MatchString(candidate) {
		return fmt.Sprintf("mcp_tool_%d", idx)
	}
	return candidate
}

func toStringMap(m common.JSONMap) map[string]string {
	out := make(map[string]string, len(m))
	for k, v := range m {
		if s, ok := v.(string); ok {
			out[k] = s
		}
	}
	return out
}

func toAdminToolDTO(t mcpentity.MCPTool) AdminToolDTO {
	schema := map[string]any(t.InputSchemaJSON)
	if schema == nil {
		schema = map[string]any{}
	}
	return AdminToolDTO{
		ID:                      t.ID,
		ServerID:                t.ServerID,
		RemoteName:              t.RemoteName,
		ModelName:               t.ModelName,
		Description:             t.Description,
		InputSchema:             schema,
		RequiresApproval:        t.RequiresApproval,
		DisplayName:             t.DisplayName,
		ApprovalSummaryTemplate: t.ApprovalSummaryTemplate,
		ParameterLabels:         toStringMap(t.ParameterLabelsJSON),
		ResultLabels:            toStringMap(t.ResultLabelsJSON),
		CreatedAt:               t.CreatedAt,
	}
}

func (m *ToolManager) loadServerGrants(ctx context.Context, serverID string) ([]access.VisibilityGrantInput, error) {
	var rows []accessentity.ResourceVisibilityGrant
	if err := m.db.WithContext(ctx).
		Where("resource_type = ? AND resource_id = ?", string(access.ResourceMCPServer), serverID).
		Find(&rows).Error; err != nil {
		return nil, err
	}
	out := make([]access.VisibilityGrantInput, 0, len(rows))
	for _, r := range rows {
		out = append(out, access.VisibilityGrantInput{
			TargetType:            access.GrantTargetType(r.TargetType),
			TargetID:              r.TargetID,
			IncludeSubdepartments: r.IncludeSubdepartments,
		})
	}
	return out, nil
}

func (m *ToolManager) toServerDTO(ctx context.Context, srv mcpentity.MCPServer) (*MCPServerDTO, error) {
	grants, err := m.loadServerGrants(ctx, srv.ID)
	if err != nil {
		return nil, err
	}
	if grants == nil {
		grants = []access.VisibilityGrantInput{}
	}
	cfg := map[string]any{}
	for k, v := range srv.ConfigJSON {
		cfg[k] = v
	}
	if srv.Transport == "stdio" && cfg["args"] == nil {
		cfg["args"] = []any{}
	}
	secrets := []MCPSecretMetadataDTO{}
	if len(srv.SecretsCiphertext) > 0 && m.cipher != nil && srv.KeyVersion != nil {
		if plain, decErr := m.cipher.Open(srv.ID, secretPurposeForTransport(srv.Transport), srv.SecretsCiphertext, srv.SecretsNonce, *srv.KeyVersion); decErr == nil && len(plain) > 0 {
			keys := make([]string, 0, len(plain))
			for k := range plain {
				keys = append(keys, k)
			}
			sort.Strings(keys)
			for _, k := range keys {
				secrets = append(secrets, MCPSecretMetadataDTO{Name: k, HasValue: true})
			}
		}
	}
	return &MCPServerDTO{
		ID:                srv.ID,
		Name:              srv.Name,
		Transport:         srv.Transport,
		Config:            cfg,
		Secrets:           secrets,
		ConfigVersion:     srv.ConfigVersion,
		Enabled:           srv.Enabled,
		VisibilityScope:   srv.VisibilityScope,
		OwnerDepartmentID: srv.OwnerDepartmentID,
		VisibilityGrants:  grants,
		HasSecrets:        len(srv.SecretsCiphertext) > 0,
		CreatedBy:         srv.CreatedBy,
		ToolsDiscoveredAt: srv.ToolsDiscoveredAt,
		CreatedAt:         srv.CreatedAt,
		UpdatedAt:         srv.UpdatedAt,
	}, nil
}

// RegisterMCP 注册新 MCP Server、加密凭据并执行首次工具发现。
func (m *ToolManager) RegisterMCP(ctx context.Context, actorID string, in RegisterMCPInput) (*MCPServerDTO, error) {
	name := strings.TrimSpace(in.Name)
	if name == "" || (in.Transport != "http" && in.Transport != "stdio") {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "mcp_request_invalid")
	}
	scope := in.VisibilityScope
	if scope == "" {
		scope = access.VisibilityCompany
	}
	normDeptID, normGrants, err := m.access.ValidateAndNormalizeVisibility(ctx, access.ResourceMCPServer, scope, in.OwnerDepartmentID, in.VisibilityGrants)
	if err != nil {
		return nil, err
	}

	var existingCount int64
	if err := m.db.WithContext(ctx).Model(&mcpentity.MCPServer{}).
		Where("name = ? AND deleted_at IS NULL", name).
		Count(&existingCount).Error; err != nil {
		return nil, err
	}
	if existingCount > 0 {
		return nil, common.NewDomainError(http.StatusConflict, "mcp_conflict")
	}

	discovered, err := m.mcpCli.DiscoverTools(ctx, in.Transport, in.Config, in.Secrets)
	if err != nil {
		return nil, err
	}

	serverID := common.NewID("mcp")
	var ct, nonce []byte
	var keyVer *int
	if len(in.Secrets) > 0 {
		if m.cipher == nil {
			return nil, common.NewDomainError(http.StatusServiceUnavailable, "mcp_unavailable")
		}
		sealed, err := m.cipher.Seal(serverID, secretPurposeForTransport(in.Transport), in.Secrets)
		if err != nil {
			return nil, common.NewDomainError(http.StatusUnprocessableEntity, "mcp_request_invalid")
		}
		ct = sealed.Ciphertext
		nonce = sealed.Nonce
		kv := sealed.KeyVersion
		keyVer = &kv
	}

	now := common.NowUTC()
	srv := mcpentity.MCPServer{
		ID:                serverID,
		Name:              name,
		Transport:         in.Transport,
		ConfigJSON:        common.JSONMap(configToMap(in.Config)),
		SecretsCiphertext: ct,
		SecretsNonce:      nonce,
		KeyVersion:        keyVer,
		ConfigVersion:     1,
		Enabled:           true,
		VisibilityScope:   string(scope),
		OwnerDepartmentID: normDeptID,
		CreatedBy:         &actorID,
		CreatedAt:         now,
		UpdatedAt:         now,
		ToolsDiscoveredAt: &now,
	}

	err = m.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		if err := tx.Create(&srv).Error; err != nil {
			return err
		}
		if err := m.access.ReplaceResourceGrants(ctx, tx, access.ResourceMCPServer, srv.ID, normGrants); err != nil {
			return err
		}
		for i, dt := range discovered {
			schema := dt.InputSchema
			if schema == nil {
				schema = map[string]any{"type": "object", "properties": map[string]any{}}
			}
			toolRow := mcpentity.MCPTool{
				ID:                  common.NewID("mcptool"),
				ServerID:            srv.ID,
				RemoteName:          dt.RemoteName,
				ModelName:           makeModelToolName(srv.ID, dt.RemoteName, i),
				Description:         dt.Description,
				InputSchemaJSON:     common.JSONMap(schema),
				RequiresApproval:    false,
				ParameterLabelsJSON: common.JSONMap{},
				ResultLabelsJSON:    common.JSONMap{},
				CreatedAt:           now,
			}
			if err := tx.Create(&toolRow).Error; err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return m.toServerDTO(ctx, srv)
}

// ListMCPServers 分页列出未软删除的 MCP Server。
func (m *ToolManager) ListMCPServers(ctx context.Context, offset, limit int) ([]MCPServerDTO, int64, error) {
	if limit < 1 || limit > 100 {
		limit = 20
	}
	var total int64
	q := m.db.WithContext(ctx).Model(&mcpentity.MCPServer{}).Where("deleted_at IS NULL")
	if err := q.Count(&total).Error; err != nil {
		return nil, 0, err
	}
	var rows []mcpentity.MCPServer
	if err := q.Order("created_at DESC, id DESC").Offset(offset).Limit(limit).Find(&rows).Error; err != nil {
		return nil, 0, err
	}
	items := make([]MCPServerDTO, 0, len(rows))
	for _, r := range rows {
		dto, err := m.toServerDTO(ctx, r)
		if err != nil {
			return nil, 0, err
		}
		items = append(items, *dto)
	}
	return items, total, nil
}

// GetMCPServer 获取单个未软删除的 MCP Server。
func (m *ToolManager) GetMCPServer(ctx context.Context, serverID string) (*MCPServerDTO, error) {
	var srv mcpentity.MCPServer
	if err := m.db.WithContext(ctx).Where("id = ? AND deleted_at IS NULL", serverID).First(&srv).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "resource_not_found")
		}
		return nil, err
	}
	return m.toServerDTO(ctx, srv)
}

func (m *ToolManager) openSecrets(srv mcpentity.MCPServer) (map[string]string, error) {
	if len(srv.SecretsCiphertext) == 0 {
		return map[string]string{}, nil
	}
	if m.cipher == nil || srv.KeyVersion == nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "mcp_unavailable")
	}
	out, err := m.cipher.Open(srv.ID, secretPurposeForTransport(srv.Transport), srv.SecretsCiphertext, srv.SecretsNonce, *srv.KeyVersion)
	if err != nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "mcp_unavailable")
	}
	return out, nil
}

// PatchMCP 局部保密更新 MCP Server，保留未提及的原加密凭据，可选触发重发现。
func (m *ToolManager) PatchMCP(ctx context.Context, serverID string, in PatchMCPInput) (*MCPServerDTO, error) {
	var srv mcpentity.MCPServer
	if err := m.db.WithContext(ctx).Where("id = ? AND deleted_at IS NULL", serverID).First(&srv).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "resource_not_found")
		}
		return nil, err
	}
	if srv.ConfigVersion != in.ExpectedConfigVersion {
		return nil, common.NewDomainError(http.StatusConflict, "mcp_config_version_conflict")
	}

	secretsMap, err := m.openSecrets(srv)
	if err != nil {
		return nil, err
	}
	secretsModified := false
	for _, rmKey := range in.SecretsRemove {
		if _, exists := secretsMap[rmKey]; exists {
			delete(secretsMap, rmKey)
			secretsModified = true
		}
	}
	for k, v := range in.SecretsUpsert {
		secretsMap[k] = v
		secretsModified = true
	}

	cfgMap := map[string]any(srv.ConfigJSON)
	if cfgMap == nil {
		cfgMap = map[string]any{}
	}
	for k, v := range in.ConfigPatch {
		cfgMap[k] = v
	}

	newName := srv.Name
	if in.Name != nil {
		trimmed := strings.TrimSpace(*in.Name)
		if trimmed == "" {
			return nil, common.NewDomainError(http.StatusUnprocessableEntity, "mcp_request_invalid")
		}
		newName = trimmed
	}

	newScope := access.VisibilityScope(srv.VisibilityScope)
	if in.VisibilityScope != nil {
		newScope = *in.VisibilityScope
	}
	newDept := srv.OwnerDepartmentID
	if in.OwnerDepartmentSet {
		newDept = in.OwnerDepartmentID
	}
	var normGrants []access.VisibilityGrantInput
	if in.VisibilityGrantsSet {
		normGrants = in.VisibilityGrants
	} else {
		normGrants, err = m.loadServerGrants(ctx, srv.ID)
		if err != nil {
			return nil, err
		}
	}
	normDept, normGrants, err := m.access.ValidateAndNormalizeVisibility(ctx, access.ResourceMCPServer, newScope, newDept, normGrants)
	if err != nil {
		return nil, err
	}

	var discovered []mcp.DiscoveredTool
	if in.Rediscover {
		discovered, err = m.mcpCli.DiscoverTools(ctx, srv.Transport, mapToConfig(cfgMap), secretsMap)
		if err != nil {
			return nil, err
		}
	}

	now := common.NowUTC()
	updates := map[string]any{
		"name":                newName,
		"config_json":         common.JSONMap(cfgMap),
		"visibility_scope":    string(newScope),
		"owner_department_id": normDept,
		"config_version":      srv.ConfigVersion + 1,
		"updated_at":          now,
	}
	if in.Enabled != nil {
		updates["enabled"] = *in.Enabled
	}
	if secretsModified {
		if len(secretsMap) == 0 {
			updates["secrets_ciphertext"] = nil
			updates["secrets_nonce"] = nil
			updates["key_version"] = nil
		} else {
			if m.cipher == nil {
				return nil, common.NewDomainError(http.StatusServiceUnavailable, "mcp_unavailable")
			}
			sealed, err := m.cipher.Seal(srv.ID, secretPurposeForTransport(srv.Transport), secretsMap)
			if err != nil {
				return nil, common.NewDomainError(http.StatusUnprocessableEntity, "mcp_request_invalid")
			}
			updates["secrets_ciphertext"] = sealed.Ciphertext
			updates["secrets_nonce"] = sealed.Nonce
			updates["key_version"] = sealed.KeyVersion
		}
	}
	if in.Rediscover {
		updates["tools_discovered_at"] = now
	}

	err = m.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		res := tx.Model(&mcpentity.MCPServer{}).
			Where("id = ? AND config_version = ? AND deleted_at IS NULL", srv.ID, in.ExpectedConfigVersion).
			Updates(updates)
		if res.Error != nil {
			return res.Error
		}
		if res.RowsAffected == 0 {
			return common.NewDomainError(http.StatusConflict, "mcp_config_version_conflict")
		}
		if err := m.access.ReplaceResourceGrants(ctx, tx, access.ResourceMCPServer, srv.ID, normGrants); err != nil {
			return err
		}
		if in.Rediscover {
			if err := m.reconcileDiscoveredTools(ctx, tx, srv.ID, discovered, now); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return m.GetMCPServer(ctx, srv.ID)
}

// SetMCPEnabled 原子切换 MCP Server 启停状态并递增配置版本号。
func (m *ToolManager) SetMCPEnabled(ctx context.Context, serverID string, enabled bool, expectedVersion *int) (*MCPServerDTO, error) {
	err := m.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var srv mcpentity.MCPServer
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			Where("id = ? AND deleted_at IS NULL", serverID).
			First(&srv).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "resource_not_found")
			}
			return err
		}
		if expectedVersion != nil && srv.ConfigVersion != *expectedVersion {
			return common.NewDomainError(http.StatusConflict, "mcp_config_version_conflict")
		}
		return tx.Model(&srv).Updates(map[string]any{
			"enabled":        enabled,
			"config_version": srv.ConfigVersion + 1,
			"updated_at":     common.NowUTC(),
		}).Error
	})
	if err != nil {
		return nil, err
	}
	return m.GetMCPServer(ctx, serverID)
}

// RediscoverMCP 使用已存加密凭据重发现工具并按 remote_name 无损增量对齐。
func (m *ToolManager) RediscoverMCP(ctx context.Context, serverID string) (*MCPServerDTO, error) {
	var srv mcpentity.MCPServer
	if err := m.db.WithContext(ctx).Where("id = ? AND deleted_at IS NULL", serverID).First(&srv).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "resource_not_found")
		}
		return nil, err
	}
	secretsMap, err := m.openSecrets(srv)
	if err != nil {
		return nil, err
	}
	discovered, err := m.mcpCli.DiscoverTools(ctx, srv.Transport, mapToConfig(map[string]any(srv.ConfigJSON)), secretsMap)
	if err != nil {
		return nil, err
	}
	now := common.NowUTC()
	err = m.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		res := tx.Model(&mcpentity.MCPServer{}).
			Where("id = ? AND config_version = ? AND deleted_at IS NULL", srv.ID, srv.ConfigVersion).
			Updates(map[string]any{
				"config_version":      srv.ConfigVersion + 1,
				"tools_discovered_at": now,
				"updated_at":          now,
			})
		if res.Error != nil {
			return res.Error
		}
		if res.RowsAffected == 0 {
			return common.NewDomainError(http.StatusConflict, "mcp_config_version_conflict")
		}
		return m.reconcileDiscoveredTools(ctx, tx, srv.ID, discovered, now)
	})
	if err != nil {
		return nil, err
	}
	return m.GetMCPServer(ctx, srv.ID)
}

// reconcileDiscoveredTools 按 remote_name 无损对齐工具：保留既有 ID、审批开关与中文展示配置。
func (m *ToolManager) reconcileDiscoveredTools(ctx context.Context, tx *gorm.DB, serverID string, discovered []mcp.DiscoveredTool, now time.Time) error {
	var existing []mcpentity.MCPTool
	if err := tx.WithContext(ctx).Where("server_id = ?", serverID).Find(&existing).Error; err != nil {
		return err
	}
	existingByRemote := make(map[string]mcpentity.MCPTool, len(existing))
	for _, t := range existing {
		existingByRemote[t.RemoteName] = t
	}
	seenRemote := make(map[string]struct{}, len(discovered))

	for i, dt := range discovered {
		seenRemote[dt.RemoteName] = struct{}{}
		schema := dt.InputSchema
		if schema == nil {
			schema = map[string]any{"type": "object", "properties": map[string]any{}}
		}
		if cur, ok := existingByRemote[dt.RemoteName]; ok {
			if err := tx.WithContext(ctx).Model(&cur).Updates(map[string]any{
				"description":       dt.Description,
				"input_schema_json": common.JSONMap(schema),
			}).Error; err != nil {
				return err
			}
		} else {
			row := mcpentity.MCPTool{
				ID:                  common.NewID("mcptool"),
				ServerID:            serverID,
				RemoteName:          dt.RemoteName,
				ModelName:           makeModelToolName(serverID, dt.RemoteName, i),
				Description:         dt.Description,
				InputSchemaJSON:     common.JSONMap(schema),
				RequiresApproval:    false,
				ParameterLabelsJSON: common.JSONMap{},
				ResultLabelsJSON:    common.JSONMap{},
				CreatedAt:           now,
			}
			if err := tx.WithContext(ctx).Create(&row).Error; err != nil {
				return err
			}
		}
	}

	var deleteIDs []string
	for _, t := range existing {
		if _, ok := seenRemote[t.RemoteName]; !ok {
			deleteIDs = append(deleteIDs, t.ID)
		}
	}
	if len(deleteIDs) > 0 {
		if err := tx.WithContext(ctx).Where("id IN ?", deleteIDs).Delete(&mcpentity.MCPTool{}).Error; err != nil {
			return err
		}
	}
	return nil
}

// UnregisterMCP 软删除 MCP Server 并删除其关联工具。
func (m *ToolManager) UnregisterMCP(ctx context.Context, serverID string) error {
	return m.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var srv mcpentity.MCPServer
		if err := tx.Where("id = ? AND deleted_at IS NULL", serverID).First(&srv).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "resource_not_found")
			}
			return err
		}
		now := common.NowUTC()
		if err := tx.Model(&srv).Updates(map[string]any{
			"deleted_at": now,
			"enabled":    false,
			"updated_at": now,
		}).Error; err != nil {
			return err
		}
		return tx.Where("server_id = ?", srv.ID).Delete(&mcpentity.MCPTool{}).Error
	})
}

// ListServerTools 分页查询指定 Server 下的工具。
func (m *ToolManager) ListServerTools(ctx context.Context, serverID string, offset, limit int) ([]AdminToolDTO, int64, error) {
	if limit < 1 || limit > 100 {
		limit = 20
	}
	var srvCount int64
	if err := m.db.WithContext(ctx).Model(&mcpentity.MCPServer{}).Where("id = ? AND deleted_at IS NULL", serverID).Count(&srvCount).Error; err != nil {
		return nil, 0, err
	}
	if srvCount == 0 {
		return nil, 0, common.NewDomainError(http.StatusNotFound, "resource_not_found")
	}
	var total int64
	q := m.db.WithContext(ctx).Model(&mcpentity.MCPTool{}).Where("server_id = ?", serverID)
	if err := q.Count(&total).Error; err != nil {
		return nil, 0, err
	}
	var rows []mcpentity.MCPTool
	if err := q.Order("created_at ASC, id ASC").Offset(offset).Limit(limit).Find(&rows).Error; err != nil {
		return nil, 0, err
	}
	out := make([]AdminToolDTO, 0, len(rows))
	for _, r := range rows {
		out = append(out, toAdminToolDTO(r))
	}
	return out, total, nil
}

// ListPublicTools 返回当前用户拥有权限且已启用 Server 下的工具目录。
func (m *ToolManager) ListPublicTools(ctx context.Context, userID string, offset, limit int) ([]PublicToolDTO, int64, error) {
	if limit < 1 || limit > 100 {
		limit = 20
	}
	snap, err := m.access.GetUserSnapshot(ctx, userID)
	if err != nil {
		return nil, 0, err
	}
	var servers []mcpentity.MCPServer
	if err := m.db.WithContext(ctx).Where("enabled = true AND deleted_at IS NULL").Find(&servers).Error; err != nil {
		return nil, 0, err
	}
	readableServerIDs := make([]string, 0)
	for _, srv := range servers {
		ok, err := m.access.CanReadTarget(ctx, userID, access.ResourceAccessTarget{
			ResourceType:      access.ResourceMCPServer,
			ResourceID:        srv.ID,
			VisibilityScope:   access.VisibilityScope(srv.VisibilityScope),
			OwnerDepartmentID: srv.OwnerDepartmentID,
		}, snap)
		if err != nil {
			return nil, 0, err
		}
		if ok {
			readableServerIDs = append(readableServerIDs, srv.ID)
		}
	}
	if len(readableServerIDs) == 0 {
		return []PublicToolDTO{}, 0, nil
	}
	var total int64
	q := m.db.WithContext(ctx).Model(&mcpentity.MCPTool{}).Where("server_id IN ?", readableServerIDs)
	if err := q.Count(&total).Error; err != nil {
		return nil, 0, err
	}
	var rows []mcpentity.MCPTool
	if err := q.Order("created_at ASC, id ASC").Offset(offset).Limit(limit).Find(&rows).Error; err != nil {
		return nil, 0, err
	}
	out := make([]PublicToolDTO, 0, len(rows))
	for _, r := range rows {
		schema := map[string]any(r.InputSchemaJSON)
		if schema == nil {
			schema = map[string]any{}
		}
		out = append(out, PublicToolDTO{
			ID:          r.ID,
			ServerID:    r.ServerID,
			RemoteName:  r.RemoteName,
			ModelName:   r.ModelName,
			Description: r.Description,
			DisplayName: r.DisplayName,
			InputSchema: schema,
		})
	}
	return out, total, nil
}

// ListAdminTools 分页列出全量工具配置。
func (m *ToolManager) ListAdminTools(ctx context.Context, offset, limit int) ([]AdminToolDTO, int64, error) {
	if limit < 1 || limit > 100 {
		limit = 20
	}
	var total int64
	q := m.db.WithContext(ctx).Table("mcp_tools t").
		Joins("JOIN mcp_servers s ON s.id = t.server_id").
		Where("s.deleted_at IS NULL")
	if err := q.Count(&total).Error; err != nil {
		return nil, 0, err
	}
	var rows []mcpentity.MCPTool
	if err := q.Select("t.*").Order("t.created_at ASC, t.id ASC").Offset(offset).Limit(limit).Find(&rows).Error; err != nil {
		return nil, 0, err
	}
	out := make([]AdminToolDTO, 0, len(rows))
	for _, r := range rows {
		out = append(out, toAdminToolDTO(r))
	}
	return out, total, nil
}

// GetAdminTool 查询单个工具配置。
func (m *ToolManager) GetAdminTool(ctx context.Context, toolID string) (*AdminToolDTO, error) {
	var row mcpentity.MCPTool
	if err := m.db.WithContext(ctx).First(&row, "id = ?", toolID).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "resource_not_found")
		}
		return nil, err
	}
	dto := toAdminToolDTO(row)
	return &dto, nil
}

// UpdateToolPolicy 局部更新工具审批策略与中文展示配置。
func (m *ToolManager) UpdateToolPolicy(ctx context.Context, toolID string, patch ToolMetadataPatch) (*AdminToolDTO, error) {
	var row mcpentity.MCPTool
	if err := m.db.WithContext(ctx).First(&row, "id = ?", toolID).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "resource_not_found")
		}
		return nil, err
	}
	updates := map[string]any{}
	if patch.RequiresApproval != nil {
		updates["requires_approval"] = *patch.RequiresApproval
	}
	if patch.DisplayNameSet {
		updates["display_name"] = patch.DisplayName
	}
	if patch.ApprovalSummaryTemplateSet {
		updates["approval_summary_template"] = patch.ApprovalSummaryTemplate
	}
	if patch.ParameterLabelsSet {
		jm := common.JSONMap{}
		for k, v := range patch.ParameterLabels {
			jm[k] = v
		}
		updates["parameter_labels_json"] = jm
	}
	if patch.ResultLabelsSet {
		jm := common.JSONMap{}
		for k, v := range patch.ResultLabels {
			jm[k] = v
		}
		updates["result_labels_json"] = jm
	}
	if len(updates) == 0 {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "mcp_request_invalid")
	}
	if err := m.db.WithContext(ctx).Model(&row).Updates(updates).Error; err != nil {
		return nil, err
	}
	return m.GetAdminTool(ctx, toolID)
}

// BatchUpdateToolApproval 单事务原子批量切换审批开关；任一工具不存在则整批回滚返回 404 mcp_tool_not_found。
func (m *ToolManager) BatchUpdateToolApproval(ctx context.Context, toolIDs []string, requiresApproval bool) ([]AdminToolDTO, error) {
	if len(toolIDs) == 0 {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "mcp_request_invalid")
	}
	var out []AdminToolDTO
	err := m.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var rows []mcpentity.MCPTool
		if err := tx.Where("id IN ?", toolIDs).Find(&rows).Error; err != nil {
			return err
		}
		found := make(map[string]struct{}, len(rows))
		for _, r := range rows {
			found[r.ID] = struct{}{}
		}
		for _, id := range toolIDs {
			if _, ok := found[id]; !ok {
				return common.NewDomainError(http.StatusNotFound, "mcp_tool_not_found")
			}
		}
		if err := tx.Model(&mcpentity.MCPTool{}).Where("id IN ?", toolIDs).Update("requires_approval", requiresApproval).Error; err != nil {
			return err
		}
		if err := tx.Where("id IN ?", toolIDs).Order("created_at ASC, id ASC").Find(&rows).Error; err != nil {
			return err
		}
		out = make([]AdminToolDTO, 0, len(rows))
		for _, r := range rows {
			out = append(out, toAdminToolDTO(r))
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return out, nil
}
