package service

import (
	"encoding/json"
	"fmt"
	"sort"
	"strings"
	"unicode"
	"unicode/utf8"

	accmodel "athena-golang/src/access/model"
	accservice "athena-golang/src/access/service"
	"athena-golang/src/config/typehandler"
	mcprepository "athena-golang/src/mcp/repository"
	secmodel "athena-golang/src/security/model"
	toolmodel "athena-golang/src/tool/model"
	"athena-golang/src/web"

	"gorm.io/gorm"
)

// ToolGovernanceService 对应 ToolGovernanceService.java，管理工具目录展示、元数据配置与批量审批策略。
type ToolGovernanceService struct {
	db            *gorm.DB
	serverRepository  *mcprepository.McpServerRepository
	toolRepository    *mcprepository.McpToolRepository
	accessService *accservice.AccessPolicyService
}

func NewToolGovernanceService(
	db *gorm.DB,
	serverRepository *mcprepository.McpServerRepository,
	toolRepository *mcprepository.McpToolRepository,
	accessService *accservice.AccessPolicyService,
) *ToolGovernanceService {
	return &ToolGovernanceService{
		db:            db,
		serverRepository:  serverRepository,
		toolRepository:    toolRepository,
		accessService: accessService,
	}
}

func (s *ToolGovernanceService) ListAdminTools(actor *secmodel.AuthContext, serverID string) (*toolmodel.AdminToolListResponse, error) {
	if actor == nil || actor.User.Role != secmodel.UserRoleSuperAdmin {
		return nil, web.ErrForbidden("admin_required")
	}
	servers, err := s.serverRepository.ListActive(nil)
	if err != nil {
		return nil, err
	}
	srvName := map[string]string{}
	var srvIDs []string
	for _, srv := range servers {
		if serverID != "" && srv.ID != serverID {
			continue
		}
		srvName[srv.ID] = srv.Name
		srvIDs = append(srvIDs, srv.ID)
	}
	tools, err := s.toolRepository.ListByServerIDs(srvIDs)
	if err != nil {
		return nil, err
	}
	items := make([]toolmodel.AdminToolResponse, 0, len(tools))
	for _, t := range tools {
		items = append(items, toolmodel.AdminToolResponse{
			ID:                      t.ID,
			ServerID:                t.ServerID,
			ServerName:              srvName[t.ServerID],
			RemoteName:              t.RemoteName,
			ModelName:               t.ModelName,
			Description:             t.Description,
			InputSchema:             map[string]any(t.InputSchemaJSON),
			RequiresApproval:        t.RequiresApproval,
			DisplayName:             t.DisplayName,
			ApprovalSummaryTemplate: t.ApprovalSummaryTemplate,
			ParameterLabels:         map[string]any(t.ParameterLabelsJSON),
			ResultLabels:            map[string]any(t.ResultLabelsJSON),
			CreatedAt:               t.CreatedAt,
		})
	}
	pageSize := max(len(items), 20)
	return &toolmodel.AdminToolListResponse{
		Items:    items,
		Total:    len(items),
		Page:     1,
		PageSize: pageSize,
	}, nil
}

func (s *ToolGovernanceService) PatchToolMetadata(actor *secmodel.AuthContext, toolID string, patch *toolmodel.ToolMetadataPatch) (*toolmodel.AdminToolResponse, error) {
	if actor == nil || actor.User.Role != secmodel.UserRoleSuperAdmin {
		return nil, web.ErrForbidden("admin_required")
	}
	t, err := s.toolRepository.SelectByID(toolID)
	if err != nil {
		return nil, err
	}
	if t == nil {
		return nil, web.ErrNotFound("tool_not_found")
	}
	if patch.RequiresApproval != nil {
		t.RequiresApproval = *patch.RequiresApproval
	}
	if patch.DisplayName != nil {
		t.DisplayName = patch.DisplayName
	}
	if patch.ApprovalSummaryTemplate != nil {
		t.ApprovalSummaryTemplate = patch.ApprovalSummaryTemplate
	}
	if patch.ParameterLabels != nil {
		t.ParameterLabelsJSON = typehandler.JSONMap(patch.ParameterLabels)
	}
	if patch.ResultLabels != nil {
		labels := typehandler.JSONMap{}
		if len(patch.ResultLabels) > 50 {
			return nil, web.ErrUnprocessable("mcp_tool_metadata_invalid")
		}
		for rawKey, rawValue := range patch.ResultLabels {
			value, ok := rawValue.(string)
			key, label := strings.TrimSpace(rawKey), strings.TrimSpace(value)
			if !ok || key == "" || label == "" || utf8.RuneCountInString(key) > 128 ||
				utf8.RuneCountInString(label) > 120 || strings.ContainsFunc(rawKey, unicode.IsControl) ||
				strings.ContainsFunc(value, unicode.IsControl) || labels[key] != nil {
				return nil, web.ErrUnprocessable("mcp_tool_metadata_invalid")
			}
			labels[key] = label
		}
		t.ResultLabelsJSON = labels
	}
	if err := s.toolRepository.UpdateByID(t); err != nil {
		return nil, err
	}
	srvName := ""
	if srv, _ := s.serverRepository.SelectByID(t.ServerID); srv != nil {
		srvName = srv.Name
	}
	return &toolmodel.AdminToolResponse{
		ID:                      t.ID,
		ServerID:                t.ServerID,
		ServerName:              srvName,
		RemoteName:              t.RemoteName,
		ModelName:               t.ModelName,
		Description:             t.Description,
		InputSchema:             map[string]any(t.InputSchemaJSON),
		RequiresApproval:        t.RequiresApproval,
		DisplayName:             t.DisplayName,
		ApprovalSummaryTemplate: t.ApprovalSummaryTemplate,
		ParameterLabels:         map[string]any(t.ParameterLabelsJSON),
		ResultLabels:            map[string]any(t.ResultLabelsJSON),
		CreatedAt:               t.CreatedAt,
	}, nil
}

func (s *ToolGovernanceService) BatchSetApproval(actor *secmodel.AuthContext, req *toolmodel.ToolBatchApprovalRequest) (*toolmodel.AdminToolBatchApprovalResponse, error) {
	if actor == nil || actor.User.Role != secmodel.UserRoleSuperAdmin {
		return nil, web.ErrForbidden("admin_required")
	}
	if req == nil || len(req.ToolIDs) == 0 {
		return &toolmodel.AdminToolBatchApprovalResponse{UpdatedCount: 0}, nil
	}
	res := s.db.Table("mcp_tools").Where("id IN ?", req.ToolIDs).Update("requires_approval", req.RequiresApproval)
	if res.Error != nil {
		return nil, res.Error
	}
	return &toolmodel.AdminToolBatchApprovalResponse{UpdatedCount: int(res.RowsAffected)}, nil
}

func (s *ToolGovernanceService) ListPublicTools(userID string) (*toolmodel.PublicToolListResponse, error) {
	enabled := true
	servers, err := s.serverRepository.ListActive(&enabled)
	if err != nil {
		return nil, err
	}
	var items []toolmodel.PublicToolResponse
	if len(servers) > 0 {
		candidates := make([]accmodel.ResourceAccessTarget, 0, len(servers))
		for i := range servers {
			candidates = append(candidates, servers[i].ToAccessTarget())
		}
		readable, err := s.accessService.FilterReadableTargets(userID, accmodel.ResourceTypeMCPServer, candidates)
		if err != nil {
			return nil, err
		}
		srvIDs := make([]string, 0, len(readable))
		for _, r := range readable {
			srvIDs = append(srvIDs, r.ResourceID)
		}
		tools, err := s.toolRepository.ListByServerIDs(srvIDs)
		if err != nil {
			return nil, err
		}
		for _, t := range tools {
			items = append(items, toolmodel.PublicToolResponse{
				ID:               t.ID,
				Name:             t.ModelName,
				DisplayName:      t.DisplayName,
				Description:      t.Description,
				Source:           "mcp",
				RequiresApproval: t.RequiresApproval,
				InputSchema:      map[string]any(t.InputSchemaJSON),
			})
		}
	}
	if items == nil {
		items = []toolmodel.PublicToolResponse{}
	}
	return &toolmodel.PublicToolListResponse{Items: items}, nil
}

func (s *ToolGovernanceService) GetAdminTool(actor *secmodel.AuthContext, toolID string) (*toolmodel.AdminToolResponse, error) {
	if actor == nil || actor.User.Role != secmodel.UserRoleSuperAdmin {
		return nil, web.ErrForbidden("admin_required")
	}
	t, err := s.toolRepository.SelectByID(toolID)
	if err != nil {
		return nil, err
	}
	if t == nil {
		return nil, web.ErrNotFound("tool_not_found")
	}
	srvName := ""
	if srv, _ := s.serverRepository.SelectByID(t.ServerID); srv != nil {
		srvName = srv.Name
	}
	return &toolmodel.AdminToolResponse{
		ID:                      t.ID,
		ServerID:                t.ServerID,
		ServerName:              srvName,
		RemoteName:              t.RemoteName,
		ModelName:               t.ModelName,
		Description:             t.Description,
		InputSchema:             map[string]any(t.InputSchemaJSON),
		RequiresApproval:        t.RequiresApproval,
		DisplayName:             t.DisplayName,
		ApprovalSummaryTemplate: t.ApprovalSummaryTemplate,
		ParameterLabels:         map[string]any(t.ParameterLabelsJSON),
		ResultLabels:            map[string]any(t.ResultLabelsJSON),
		CreatedAt:               t.CreatedAt,
	}, nil
}

func (s *ToolGovernanceService) GetPublicTool(userID, toolID string) (*toolmodel.PublicToolResponse, error) {
	t, err := s.toolRepository.SelectByID(toolID)
	if err != nil {
		return nil, err
	}
	if t == nil {
		return nil, web.ErrNotFound("tool_not_found")
	}
	srv, err := s.serverRepository.SelectByID(t.ServerID)
	if err != nil || srv == nil || !srv.Enabled {
		return nil, web.ErrNotFound("tool_not_found")
	}
	target := srv.ToAccessTarget()
	if err := s.accessService.RequireReadableOrNotFound(userID, &target, "tool_not_found"); err != nil {
		return nil, err
	}
	return &toolmodel.PublicToolResponse{
		ID:               t.ID,
		Name:             t.ModelName,
		DisplayName:      t.DisplayName,
		Description:      t.Description,
		Source:           "mcp",
		RequiresApproval: t.RequiresApproval,
		InputSchema:      map[string]any(t.InputSchemaJSON),
	}, nil
}

// FormatApprovalSummary 对应 ToolApprovalFormatter.java，将模板占位符 {param} 替换为清洗截断后的实际参数值。
func FormatApprovalSummary(template, fallbackName string, args map[string]any) string {
	safeFallback := SanitizeDisplayText(fallbackName, 120)
	if strings.TrimSpace(template) == "" {
		return "调用工具 " + safeFallback
	}
	out := template
	for k, v := range args {
		out = strings.ReplaceAll(out, "{"+k+"}", FormatArgumentValue(v))
	}
	return SanitizeDisplayText(out, 240)
}

// FormattedArgumentItem 表示经白名单映射与脱敏截断后的审批/展示参数项。
type FormattedArgumentItem struct {
	Key   string `json:"key"`
	Label string `json:"label"`
	Value string `json:"value"`
}

// ProjectWhitelistedArguments 对应 ToolApprovalFormatter.projectWhitelistedFields，按 parameter_labels 映射中文标签并统计隐藏参数数量。
func ProjectWhitelistedArguments(args map[string]any, parameterLabels map[string]any) ([]FormattedArgumentItem, int) {
	if len(args) == 0 {
		return nil, 0
	}
	if len(parameterLabels) > 0 {
		items := make([]FormattedArgumentItem, 0, len(parameterLabels))
		shown := make(map[string]struct{}, len(parameterLabels))
		for k, rawLabel := range parameterLabels {
			val, ok := args[k]
			if !ok {
				continue
			}
			label := k
			if s, ok := rawLabel.(string); ok && strings.TrimSpace(s) != "" {
				label = SanitizeDisplayText(s, 64)
			}
			items = append(items, FormattedArgumentItem{
				Key:   k,
				Label: label,
				Value: FormatArgumentValue(val),
			})
			shown[k] = struct{}{}
		}
		hidden := 0
		for k := range args {
			if _, ok := shown[k]; !ok {
				hidden++
			}
		}
		return items, hidden
	}
	items := make([]FormattedArgumentItem, 0, len(args))
	for k, v := range args {
		items = append(items, FormattedArgumentItem{
			Key:   k,
			Label: SanitizeDisplayText(k, 64),
			Value: FormatArgumentValue(v),
		})
	}
	return items, 0
}

// ProjectMCPResult builds the public outcome from explicitly labelled result fields.
func ProjectMCPResult(raw string, labels map[string]any) typehandler.JSONMap {
	items := []FormattedArgumentItem{}
	var response map[string]any
	if len(labels) > 0 && json.Unmarshal([]byte(raw), &response) == nil {
		payload, _ := response["structuredContent"].(map[string]any)
		if payload == nil {
			content, _ := response["content"].([]any)
			var text strings.Builder
			for _, block := range content {
				item, _ := block.(map[string]any)
				if item["type"] == "text" {
					value, _ := item["text"].(string)
					text.WriteString(value)
					text.WriteByte('\n')
				}
			}
			if json.Unmarshal([]byte(text.String()), &payload) != nil {
				payload = nil
			}
		}
		for key, rawLabel := range labels {
			label, validLabel := rawLabel.(string)
			if value, exists := payload[key]; exists && validLabel {
				items = append(items, FormattedArgumentItem{Key: key, Label: SanitizeDisplayText(label, 120), Value: FormatArgumentValue(value)})
			}
		}
	}
	sort.Slice(items, func(i, j int) bool { return items[i].Key < items[j].Key })
	return typehandler.JSONMap{"status": "ok", "summary": "", "formatted_results": items, "truncated": false}
}

// FormatArgumentValue 将任意参数值格式化为安全的单行展示文本。
func FormatArgumentValue(v any) string {
	if v == nil {
		return ""
	}
	switch val := v.(type) {
	case string:
		return SanitizeDisplayText(val, 200)
	case []any:
		return fmt.Sprintf("共 %d 项", len(val))
	case map[string]any:
		return fmt.Sprintf("共 %d 个字段", len(val))
	default:
		return SanitizeDisplayText(fmt.Sprintf("%v", val), 200)
	}
}

// SanitizeDisplayText 去除控制字符、折叠空白并按字符上限安全截断。
func SanitizeDisplayText(raw string, maxRunes int) string {
	var sb strings.Builder
	prevSpace := false
	for _, r := range raw {
		if r == '\r' || r == '\n' || r == '\t' || r == ' ' {
			if !prevSpace && sb.Len() > 0 {
				sb.WriteByte(' ')
				prevSpace = true
			}
		} else if r >= 32 && r != 127 {
			sb.WriteRune(r)
			prevSpace = false
		}
	}
	out := strings.TrimSpace(sb.String())
	if maxRunes > 0 {
		runes := []rune(out)
		if len(runes) > maxRunes {
			return strings.TrimSpace(string(runes[:maxRunes])) + "..."
		}
	}
	return out
}
