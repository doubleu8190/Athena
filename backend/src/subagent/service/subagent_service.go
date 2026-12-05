package service

import (
	"strings"

	accmodel "athena-golang/src/access/model"
	accservice "athena-golang/src/access/service"
	"athena-golang/src/common"
	"athena-golang/src/config"
	"athena-golang/src/config/typehandler"
	llmrepository "athena-golang/src/llm/repository"
	mcprepository "athena-golang/src/mcp/repository"
	secmodel "athena-golang/src/security/model"
	subentity "athena-golang/src/subagent/entity"
	subrepository "athena-golang/src/subagent/repository"
	submodel "athena-golang/src/subagent/model"
	"athena-golang/src/web"

	"gorm.io/gorm"
)

var builtinAvailableTools = []submodel.AvailableToolItemResponse{
	{ToolID: "builtin_knowledge_search", Name: "knowledge_search", Description: "检索已授权的企业知识库文档片段", Source: "builtin", RequiresApproval: false},
	{ToolID: "builtin_session_file_list", Name: "list_session_files", Description: "列出当前会话上传的文件清单", Source: "builtin", RequiresApproval: false},
	{ToolID: "builtin_session_file_read", Name: "read_session_file", Description: "读取当前会话中指定文本文件内容", Source: "builtin", RequiresApproval: false},
	{ToolID: "builtin_save_user_memory", Name: "save_user_memory", Description: "记录用户的长期偏好与工作上下文", Source: "builtin", RequiresApproval: false},
	{ToolID: "builtin_skill_load", Name: "skill_load", Description: "加载已启用技能的完整操作指南", Source: "builtin", RequiresApproval: false},
	{ToolID: "builtin_skill_read_resource", Name: "skill_read_resource", Description: "读取技能包内的模板或参考文件", Source: "builtin", RequiresApproval: false},
	{ToolID: "builtin_skill_execute", Name: "skill_execute", Description: "执行已启用技能包中声明的脚本（支持 Python / Bash / Node.js）", Source: "builtin", RequiresApproval: false},
	{ToolID: "builtin_sandbox_execute", Name: "sandbox_execute", Description: "在隔离沙盒容器中执行临时编写的 Python / Bash / Node.js 脚本", Source: "builtin", RequiresApproval: true},
}

var builtinToolIDSet = func() map[string]bool {
	m := map[string]bool{
		"builtin_list_session_files": true,
		"builtin_read_session_file":  true,
	}
	for _, t := range builtinAvailableTools {
		m[t.ToolID] = true
	}
	return m
}()

type SubagentService struct {
	db                 *gorm.DB
	subagentRepository     *subrepository.SubagentRepository
	mcpServerRepository    *mcprepository.McpServerRepository
	mcpToolRepository      *mcprepository.McpToolRepository
	modelProfileRepository *llmrepository.LlmModelProfileVersionRepository
	accessService      *accservice.AccessPolicyService
}

func NewSubagentService(
	db *gorm.DB,
	subagentRepository *subrepository.SubagentRepository,
	mcpServerRepository *mcprepository.McpServerRepository,
	mcpToolRepository *mcprepository.McpToolRepository,
	modelProfileRepository *llmrepository.LlmModelProfileVersionRepository,
	accessService *accservice.AccessPolicyService,
) *SubagentService {
	return &SubagentService{
		db:                 db,
		subagentRepository:     subagentRepository,
		mcpServerRepository:    mcpServerRepository,
		mcpToolRepository:      mcpToolRepository,
		modelProfileRepository: modelProfileRepository,
		accessService:      accessService,
	}
}

func (s *SubagentService) ListSubagents(actor *secmodel.AuthContext, offset, limit int, enabled *bool) (*submodel.SubagentListResponse, error) {
	if err := requireAdminOrDeptAdmin(actor); err != nil {
		return nil, err
	}
	safeOffset := max(0, offset)
	safeLimit := min(100, max(1, limit))
	all, err := s.subagentRepository.ListNotDeleted(enabled)
	if err != nil {
		return nil, err
	}
	snapshot, err := s.accessService.GetUserSnapshot(actor.User.ID)
	if err != nil {
		return nil, err
	}
	var manageable []subentity.SubagentEntity
	for _, item := range all {
		dept := ""
		if item.OwnerDepartmentID != nil {
			dept = *item.OwnerDepartmentID
		}
		if accservice.EvaluateCanManage(snapshot, accmodel.ResourceTypeSubagent, accmodel.VisibilityScope(item.VisibilityScope), "", dept) {
			manageable = append(manageable, item)
		}
	}
	from := min(safeOffset, len(manageable))
	to := min(from+safeLimit, len(manageable))
	page := manageable[from:to]
	ids := make([]string, 0, len(page))
	for _, p := range page {
		ids = append(ids, p.ID)
	}
	grantsMap, err := s.accessService.ListGrantsForResources(accmodel.ResourceTypeSubagent, ids)
	if err != nil {
		return nil, err
	}
	items := make([]submodel.SubagentResponse, 0, len(page))
	for i := range page {
		items = append(items, submodel.SubagentResponseFromEntity(&page[i], grantsMap[page[i].ID]))
	}
	return &submodel.SubagentListResponse{Items: items, Total: len(manageable), Offset: safeOffset, Limit: safeLimit}, nil
}

func (s *SubagentService) ListAvailableTools(actor *secmodel.AuthContext) (*submodel.SubagentAvailableToolsResponse, error) {
	if err := requireAdminOrDeptAdmin(actor); err != nil {
		return nil, err
	}
	groups := []submodel.AvailableToolGroupResponse{
		{GroupKey: "builtin", GroupLabel: "平台内置工具", Items: builtinAvailableTools},
	}
	enabled := true
	servers, err := s.mcpServerRepository.ListActive(&enabled)
	if err != nil {
		return nil, err
	}
	if len(servers) > 0 {
		candidates := make([]accmodel.ResourceAccessTarget, 0, len(servers))
		srvMap := map[string]string{}
		for i := range servers {
			candidates = append(candidates, servers[i].ToAccessTarget())
			srvMap[servers[i].ID] = servers[i].Name
		}
		readable, err := s.accessService.FilterReadableTargets(actor.User.ID, accmodel.ResourceTypeMCPServer, candidates)
		if err != nil {
			return nil, err
		}
		if len(readable) > 0 {
			srvIDs := make([]string, 0, len(readable))
			for _, r := range readable {
				srvIDs = append(srvIDs, r.ResourceID)
			}
			tools, err := s.mcpToolRepository.ListByServerIDs(srvIDs)
			if err != nil {
				return nil, err
			}
			mcpItems := make([]submodel.AvailableToolItemResponse, 0, len(tools))
			for _, t := range tools {
				sid := t.ServerID
				sname := srvMap[sid]
				mcpItems = append(mcpItems, submodel.AvailableToolItemResponse{
					ToolID:           t.ID,
					Name:             t.ModelName,
					Description:      t.Description,
					Source:           "mcp",
					RequiresApproval: t.RequiresApproval,
					ServerID:         &sid,
					ServerName:       &sname,
				})
			}
			if len(mcpItems) > 0 {
				groups = append(groups, submodel.AvailableToolGroupResponse{
					GroupKey:   "mcp",
					GroupLabel: "MCP 外部工具",
					Items:      mcpItems,
				})
			}
		}
	}
	return &submodel.SubagentAvailableToolsResponse{Groups: groups}, nil
}

func (s *SubagentService) CreateSubagent(actor *secmodel.AuthContext, req *submodel.SubagentCreateRequest) (*submodel.SubagentResponse, error) {
	if err := requireAdminOrDeptAdmin(actor); err != nil {
		return nil, err
	}
	if req == nil {
		return nil, web.ErrUnprocessable("subagent_slug_invalid")
	}
	slug, err := validateSlug(req.Slug)
	if err != nil {
		return nil, err
	}
	name, err := validateName(req.Name)
	if err != nil {
		return nil, err
	}
	desc, err := validateDescription(req.Description)
	if err != nil {
		return nil, err
	}
	prompt, err := validateSystemPrompt(req.SystemPrompt)
	if err != nil {
		return nil, err
	}
	modelProfileID, err := s.validateModelProfile(req.ModelProfileID)
	if err != nil {
		return nil, err
	}
	allowedTools, err := s.validateAllowedTools(req.AllowedToolIDs)
	if err != nil {
		return nil, err
	}
	if err := validateMaxLlm(req.MaxLlmRequests); err != nil {
		return nil, err
	}
	if err := validateTimeout(req.TimeoutSeconds); err != nil {
		return nil, err
	}

	scopeStr := strings.TrimSpace(req.VisibilityScope)
	if scopeStr == "" {
		scopeStr = "company"
	}
	scope, err := accmodel.ParseVisibilityScope(scopeStr)
	if err != nil {
		return nil, web.ErrUnprocessable("visibility_scope_invalid")
	}
	ownerDept := ""
	if req.OwnerDepartmentID != nil {
		ownerDept = *req.OwnerDepartmentID
	}
	grantsIn, hasGrants, err := toSubagentGrantInputs(req.VisibilityGrants)
	if err != nil {
		return nil, err
	}
	resolvedVis, err := s.accessService.ResolveAndValidateVisibility(
		actor.User.ID, accmodel.ResourceTypeSubagent, scope, ownerDept, grantsIn, hasGrants, true, nil, false,
	)
	if err != nil {
		return nil, err
	}
	cnt, err := s.subagentRepository.CountActiveBySlug(slug, "")
	if err != nil {
		return nil, err
	}
	if cnt > 0 {
		return nil, web.ErrConflict("subagent_slug_conflict")
	}

	now := config.NowUTC()
	id := common.NewID("subagent")
	enabled := true
	if req.Enabled != nil {
		enabled = *req.Enabled
	}
	var deptPtr *string
	if resolvedVis.OwnerDepartmentID != "" {
		d := resolvedVis.OwnerDepartmentID
		deptPtr = &d
	}
	cb := actor.User.ID
	e := &subentity.SubagentEntity{
		ID:                id,
		Slug:              slug,
		Name:              name,
		Description:       desc,
		SystemPrompt:      prompt,
		ModelProfileID:    modelProfileID,
		AllowedToolIDs:    typehandler.StringList(allowedTools),
		Enabled:           enabled,
		VisibilityScope:   resolvedVis.VisibilityScope.Value(),
		OwnerDepartmentID: deptPtr,
		MaxLlmRequests:    req.MaxLlmRequests,
		TimeoutSeconds:    req.TimeoutSeconds,
		Version:           1,
		CreatedBy:         &cb,
		CreatedAt:         now,
		UpdatedAt:         now,
	}
	if err := s.subagentRepository.Insert(e); err != nil {
		return nil, web.ErrConflict("subagent_slug_conflict")
	}
	var grants []accmodel.VisibilityGrant
	if resolvedVis.VisibilityScope == accmodel.VisibilityScopeDepartment && resolvedVis.Grants != nil {
		grants, err = s.accessService.ReplaceResourceGrants(accmodel.ResourceTypeSubagent, id, resolvedVis.Grants)
		if err != nil {
			return nil, err
		}
	}
	resp := submodel.SubagentResponseFromEntity(e, grants)
	return &resp, nil
}

func (s *SubagentService) UpdateSubagent(actor *secmodel.AuthContext, subagentID string, req *submodel.SubagentUpdateRequest) (*submodel.SubagentResponse, error) {
	if err := requireAdminOrDeptAdmin(actor); err != nil {
		return nil, err
	}
	if req == nil {
		return nil, web.ErrUnprocessable("subagent_invalid")
	}

	var updated subentity.SubagentEntity
	var resolvedVis *accmodel.ResolvedVisibilityConfig
	var visChanged bool

	err := s.db.Transaction(func(tx *gorm.DB) error {
		sm := s.subagentRepository.WithDB(tx)
		e, err := sm.SelectByIDForUpdate(subagentID)
		if err != nil {
			return err
		}
		if e == nil || e.DeletedAt != nil {
			return web.ErrNotFound("subagent_not_found")
		}
		target := toSubagentTarget(e)
		if err := s.accessService.RequireManageable(actor.User.ID, &target, "subagent_not_found"); err != nil {
			return err
		}
		if req.Version != nil && *req.Version != e.Version {
			return web.ErrConflict("subagent_version_conflict")
		}
		if req.Name != nil {
			n, err := validateName(*req.Name)
			if err != nil {
				return err
			}
			e.Name = n
		}
		if req.Description != nil {
			d, err := validateDescription(*req.Description)
			if err != nil {
				return err
			}
			e.Description = d
		}
		if req.SystemPrompt != nil {
			sp, err := validateSystemPrompt(*req.SystemPrompt)
			if err != nil {
				return err
			}
			e.SystemPrompt = sp
		}
		if req.ModelProfileID != nil {
			mp, err := s.validateModelProfile(req.ModelProfileID)
			if err != nil {
				return err
			}
			e.ModelProfileID = mp
		}
		if req.AllowedToolIDs != nil {
			tools, err := s.validateAllowedTools(req.AllowedToolIDs)
			if err != nil {
				return err
			}
			e.AllowedToolIDs = typehandler.StringList(tools)
		}
		if req.MaxLlmRequests != nil {
			if err := validateMaxLlm(req.MaxLlmRequests); err != nil {
				return err
			}
			e.MaxLlmRequests = req.MaxLlmRequests
		}
		if req.TimeoutSeconds != nil {
			if err := validateTimeout(req.TimeoutSeconds); err != nil {
				return err
			}
			e.TimeoutSeconds = req.TimeoutSeconds
		}

		if req.VisibilityScope != nil || req.OwnerDepartmentID != nil || req.VisibilityGrants != nil {
			visChanged = true
			scopeStr := e.VisibilityScope
			if req.VisibilityScope != nil && strings.TrimSpace(*req.VisibilityScope) != "" {
				scopeStr = strings.TrimSpace(*req.VisibilityScope)
			}
			scope, err := accmodel.ParseVisibilityScope(scopeStr)
			if err != nil {
				return web.ErrUnprocessable("visibility_scope_invalid")
			}
			deptStr := ""
			if req.OwnerDepartmentID != nil {
				deptStr = *req.OwnerDepartmentID
			} else if e.OwnerDepartmentID != nil {
				deptStr = *e.OwnerDepartmentID
			}
			grantsIn, hasGrants, err := toSubagentGrantInputs(req.VisibilityGrants)
			if err != nil {
				return err
			}
			rv, err := s.accessService.ResolveAndValidateVisibility(
				actor.User.ID, accmodel.ResourceTypeSubagent, scope, deptStr, grantsIn, hasGrants, false, &target, true,
			)
			if err != nil {
				return err
			}
			resolvedVis = rv
			var deptPtr *string
			if rv.OwnerDepartmentID != "" {
				d := rv.OwnerDepartmentID
				deptPtr = &d
			}
			e.VisibilityScope = rv.VisibilityScope.Value()
			e.OwnerDepartmentID = deptPtr
		}

		e.Version++
		e.UpdatedAt = config.NowUTC()
		if err := sm.UpdateByID(e); err != nil {
			return err
		}
		updated = *e
		return nil
	})
	if err != nil {
		return nil, err
	}

	var grants []accmodel.VisibilityGrant
	if visChanged && resolvedVis != nil {
		if resolvedVis.VisibilityScope == accmodel.VisibilityScopeDepartment && resolvedVis.Grants != nil {
			grants, _ = s.accessService.ReplaceResourceGrants(accmodel.ResourceTypeSubagent, subagentID, resolvedVis.Grants)
		} else if resolvedVis.VisibilityScope == accmodel.VisibilityScopeCompany {
			_, _ = s.accessService.ReplaceResourceGrants(accmodel.ResourceTypeSubagent, subagentID, nil)
		}
	} else {
		grants, _ = s.accessService.ListGrants(accmodel.ResourceTypeSubagent, subagentID)
	}
	resp := submodel.SubagentResponseFromEntity(&updated, grants)
	return &resp, nil
}

func (s *SubagentService) GetSubagent(actor *secmodel.AuthContext, subagentID string) (*submodel.SubagentResponse, error) {
	if err := requireAdminOrDeptAdmin(actor); err != nil {
		return nil, err
	}
	e, err := s.subagentRepository.SelectByID(subagentID)
	if err != nil {
		return nil, err
	}
	if e == nil || e.DeletedAt != nil {
		return nil, web.ErrNotFound("subagent_not_found")
	}
	target := toSubagentTarget(e)
	if err := s.accessService.RequireManageable(actor.User.ID, &target, "subagent_not_found"); err != nil {
		return nil, err
	}
	grants, err := s.accessService.ListGrants(accmodel.ResourceTypeSubagent, subagentID)
	if err != nil {
		return nil, err
	}
	resp := submodel.SubagentResponseFromEntity(e, grants)
	return &resp, nil
}

func (s *SubagentService) SetSubagentEnabled(actor *secmodel.AuthContext, subagentID string, enabled *bool) (*submodel.SubagentResponse, error) {
	if err := requireAdminOrDeptAdmin(actor); err != nil {
		return nil, err
	}
	var updated subentity.SubagentEntity
	err := s.db.Transaction(func(tx *gorm.DB) error {
		sm := s.subagentRepository.WithDB(tx)
		e, err := sm.SelectByIDForUpdate(subagentID)
		if err != nil {
			return err
		}
		if e == nil || e.DeletedAt != nil {
			return web.ErrNotFound("subagent_not_found")
		}
		target := toSubagentTarget(e)
		if err := s.accessService.RequireManageable(actor.User.ID, &target, "subagent_not_found"); err != nil {
			return err
		}
		e.Enabled = enabled != nil && *enabled
		e.Version++
		e.UpdatedAt = config.NowUTC()
		if err := sm.UpdateByID(e); err != nil {
			return err
		}
		updated = *e
		return nil
	})
	if err != nil {
		return nil, err
	}
	grants, _ := s.accessService.ListGrants(accmodel.ResourceTypeSubagent, subagentID)
	resp := submodel.SubagentResponseFromEntity(&updated, grants)
	return &resp, nil
}

func (s *SubagentService) DeleteSubagent(actor *secmodel.AuthContext, subagentID string) error {
	if err := requireAdminOrDeptAdmin(actor); err != nil {
		return err
	}
	err := s.db.Transaction(func(tx *gorm.DB) error {
		sm := s.subagentRepository.WithDB(tx)
		e, err := sm.SelectByIDForUpdate(subagentID)
		if err != nil {
			return err
		}
		if e == nil || e.DeletedAt != nil {
			return nil
		}
		target := toSubagentTarget(e)
		if err := s.accessService.RequireManageable(actor.User.ID, &target, "subagent_not_found"); err != nil {
			return err
		}
		now := config.NowUTC()
		e.Enabled = false
		e.DeletedAt = &now
		e.Version++
		e.UpdatedAt = now
		return sm.UpdateByID(e)
	})
	if err != nil {
		return err
	}
	return s.accessService.DeleteResourceGrants(accmodel.ResourceTypeSubagent, subagentID)
}

func (s *SubagentService) ListEnabledSubagentsForUser(userID string) ([]subentity.SubagentEntity, error) {
	enabled := true
	all, err := s.subagentRepository.ListNotDeleted(&enabled)
	if err != nil || len(all) == 0 {
		return nil, err
	}
	candidates := make([]accmodel.ResourceAccessTarget, 0, len(all))
	byID := map[string]subentity.SubagentEntity{}
	for i := range all {
		candidates = append(candidates, toSubagentTarget(&all[i]))
		byID[all[i].ID] = all[i]
	}
	readable, err := s.accessService.FilterReadableTargets(userID, accmodel.ResourceTypeSubagent, candidates)
	if err != nil {
		return nil, err
	}
	out := make([]subentity.SubagentEntity, 0, len(readable))
	for _, r := range readable {
		if item, ok := byID[r.ResourceID]; ok {
			out = append(out, item)
		}
	}
	return out, nil
}

func (s *SubagentService) validateModelProfile(raw *string) (*string, error) {
	if raw == nil || strings.TrimSpace(*raw) == "" {
		return nil, nil
	}
	id := strings.TrimSpace(*raw)
	if len(id) > submodel.MaxSubagentModelProfileIDLength {
		return nil, web.ErrUnprocessable("subagent_model_profile_id_invalid")
	}
	row, err := s.modelProfileRepository.SelectByID(id)
	if err != nil {
		return nil, err
	}
	if row == nil {
		return nil, web.ErrNotFound("model_profile_not_found")
	}
	return &id, nil
}

func (s *SubagentService) validateAllowedTools(raw []string) ([]string, error) {
	if len(raw) == 0 {
		return []string{}, nil
	}
	seen := map[string]bool{}
	var out, nonBuiltin []string
	for _, item := range raw {
		tid := strings.TrimSpace(item)
		if tid == "" || len(tid) > submodel.MaxSubagentToolIDLength {
			return nil, web.ErrUnprocessable("subagent_allowed_tools_invalid")
		}
		if submodel.ForbiddenToolIDs[tid] {
			return nil, web.ErrUnprocessable("subagent_tool_forbidden")
		}
		if !seen[tid] {
			seen[tid] = true
			out = append(out, tid)
			if !builtinToolIDSet[tid] {
				nonBuiltin = append(nonBuiltin, tid)
			}
		}
	}
	if len(out) > submodel.MaxSubagentAllowedTools {
		return nil, web.ErrUnprocessable("subagent_allowed_tools_invalid")
	}
	if len(nonBuiltin) > 0 {
		found, err := s.mcpToolRepository.ListByIDs(nonBuiltin)
		if err != nil {
			return nil, err
		}
		if len(found) != len(nonBuiltin) {
			return nil, web.ErrUnprocessable("subagent_allowed_tools_invalid")
		}
	}
	return out, nil
}

func validateSlug(raw string) (string, error) {
	slug := strings.TrimSpace(raw)
	if !submodel.SubagentSlugPattern.MatchString(slug) {
		return "", web.ErrUnprocessable("subagent_slug_invalid")
	}
	if submodel.ReservedSubagentSlugs[slug] {
		return "", web.ErrUnprocessable("subagent_slug_reserved")
	}
	return slug, nil
}

func validateName(raw string) (string, error) {
	n := strings.TrimSpace(raw)
	if n == "" || len([]rune(n)) > submodel.MaxSubagentNameLength {
		return "", web.ErrUnprocessable("subagent_name_invalid")
	}
	return n, nil
}

func validateDescription(raw string) (string, error) {
	d := strings.TrimSpace(raw)
	if d == "" || len([]rune(d)) > submodel.MaxSubagentDescriptionLength {
		return "", web.ErrUnprocessable("subagent_description_invalid")
	}
	return d, nil
}

func validateSystemPrompt(raw string) (string, error) {
	p := strings.TrimSpace(raw)
	if p == "" || len([]rune(p)) > submodel.MaxSubagentSystemPromptLength {
		return "", web.ErrUnprocessable("subagent_system_prompt_invalid")
	}
	return p, nil
}

func validateMaxLlm(v *int) error {
	if v != nil && (*v < submodel.MinSubagentMaxLlmRequests || *v > submodel.MaxSubagentMaxLlmRequests) {
		return web.ErrUnprocessable("subagent_max_llm_requests_invalid")
	}
	return nil
}

func validateTimeout(v *int) error {
	if v != nil && (*v < submodel.MinSubagentTimeoutSeconds || *v > submodel.MaxSubagentTimeoutSeconds) {
		return web.ErrUnprocessable("subagent_timeout_seconds_invalid")
	}
	return nil
}

func toSubagentTarget(e *subentity.SubagentEntity) accmodel.ResourceAccessTarget {
	dept := ""
	if e.OwnerDepartmentID != nil {
		dept = *e.OwnerDepartmentID
	}
	return accmodel.ResourceAccessTarget{
		ResourceType:      accmodel.ResourceTypeSubagent,
		ResourceID:        e.ID,
		VisibilityScope:   accmodel.VisibilityScope(e.VisibilityScope),
		OwnerDepartmentID: dept,
	}
}

func toSubagentGrantInputs(dtos []submodel.VisibilityGrantDTO) ([]accmodel.VisibilityGrantInput, bool, error) {
	if dtos == nil {
		return nil, false, nil
	}
	out := make([]accmodel.VisibilityGrantInput, 0, len(dtos))
	for _, d := range dtos {
		tt, err := accmodel.ParseGrantTargetType(d.TargetType)
		if err != nil {
			return nil, true, web.ErrUnprocessable("visibility_grant_invalid")
		}
		out = append(out, accmodel.VisibilityGrantInput{
			TargetType:            tt,
			TargetID:              d.TargetID,
			IncludeSubdepartments: d.IncludeSubdepartments,
		})
	}
	return out, true, nil
}

func requireAdminOrDeptAdmin(actor *secmodel.AuthContext) error {
	if actor == nil || (actor.User.Role != secmodel.UserRoleSuperAdmin && actor.User.Role != secmodel.UserRoleDeptAdmin) {
		return web.ErrForbidden("admin_required")
	}
	return nil
}
