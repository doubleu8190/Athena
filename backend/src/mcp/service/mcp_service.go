package service

import (
	"context"
	"regexp"
	"strings"

	accmodel "athena-golang/src/access/model"
	accservice "athena-golang/src/access/service"
	"athena-golang/src/common"
	"athena-golang/src/config"
	"athena-golang/src/config/typehandler"
	mcpclient "athena-golang/src/mcp/client"
	mcpentity "athena-golang/src/mcp/entity"
	mcprepository "athena-golang/src/mcp/repository"
	mcpmodel "athena-golang/src/mcp/model"
	"athena-golang/src/security/crypto"
	secmodel "athena-golang/src/security/model"
	"athena-golang/src/web"

	"gorm.io/gorm"
)

var nonAlnumRegex = regexp.MustCompile(`[^a-zA-Z0-9_]+`)

// McpService MCP Server 配置管理、凭据加密、工具发现与权限过滤应用服务。
type McpService struct {
	db            *gorm.DB
	serverRepository  *mcprepository.McpServerRepository
	toolRepository    *mcprepository.McpToolRepository
	accessService *accservice.AccessPolicyService
	transport     *mcpclient.McpTransportClient
	secretCipher  *crypto.SecretCipher
}

func NewMcpService(
	db *gorm.DB,
	serverRepository *mcprepository.McpServerRepository,
	toolRepository *mcprepository.McpToolRepository,
	accessService *accservice.AccessPolicyService,
	transport *mcpclient.McpTransportClient,
	secretCipher *crypto.SecretCipher,
) *McpService {
	return &McpService{
		db:            db,
		serverRepository:  serverRepository,
		toolRepository:    toolRepository,
		accessService: accessService,
		transport:     transport,
		secretCipher:  secretCipher,
	}
}

func (s *McpService) RegisterMcp(ctx context.Context, actor *secmodel.AuthContext, req *mcpmodel.McpServerCreateRequest) (*mcpmodel.McpServerResponse, error) {
	if err := requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	if req == nil || strings.TrimSpace(req.Name) == "" {
		return nil, web.ErrUnprocessable("mcp_server_invalid")
	}
	cfg, cfgMap, secrets, purpose, err := parseTransportAndSecrets(req.Transport, req.URL, req.Headers, req.Command, req.Args, req.Cwd, req.Env)
	if err != nil {
		return nil, err
	}
	scopeStr := strings.TrimSpace(req.VisibilityScope)
	if scopeStr == "" {
		scopeStr = accmodel.VisibilityScopeCompany.Value()
	}
	scope, err := accmodel.ParseVisibilityScope(scopeStr)
	if err != nil {
		return nil, web.ErrUnprocessable("visibility_scope_invalid")
	}
	ownerDept := ""
	if req.OwnerDepartmentID != nil {
		ownerDept = *req.OwnerDepartmentID
	}
	grantsIn, hasGrants, err := toGrantInputs(req.VisibilityGrants)
	if err != nil {
		return nil, err
	}
	resolvedVis, err := s.accessService.ResolveAndValidateVisibility(
		actor.User.ID, accmodel.ResourceTypeMCPServer, scope, ownerDept, grantsIn, hasGrants, true, nil, false,
	)
	if err != nil {
		return nil, err
	}

	discovered, err := s.transport.Discover(ctx, cfg, secrets)
	if err != nil {
		return nil, err
	}

	serverID := common.NewID("mcpsrv")
	var cipherText, nonce []byte
	var keyVer *int
	if len(secrets) > 0 {
		if s.secretCipher == nil {
			return nil, web.ErrUnprocessable("mcp_secret_key_missing")
		}
		sealed, err := s.secretCipher.Seal(serverID, purpose, secrets)
		if err != nil {
			return nil, web.ErrUnprocessable("mcp_secret_payload_invalid")
		}
		cipherText, nonce = sealed.Ciphertext, sealed.Nonce
		kv := sealed.KeyVersion
		keyVer = &kv
	}

	enabled := true
	if req.Enabled != nil {
		enabled = *req.Enabled
	}
	now := config.NowUTC()
	var deptPtr *string
	if resolvedVis.OwnerDepartmentID != "" {
		d := resolvedVis.OwnerDepartmentID
		deptPtr = &d
	}
	createdBy := actor.User.ID
	srv := &mcpentity.McpServerEntity{
		ID:                serverID,
		Name:              strings.TrimSpace(req.Name),
		Transport:         req.Transport,
		ConfigJSON:        typehandler.JSONMap(cfgMap),
		SecretsCiphertext: cipherText,
		SecretsNonce:      nonce,
		KeyVersion:        keyVer,
		ConfigVersion:     1,
		Enabled:           enabled,
		VisibilityScope:   resolvedVis.VisibilityScope.Value(),
		OwnerDepartmentID: deptPtr,
		CreatedBy:         &createdBy,
		CreatedAt:         now,
		UpdatedAt:         now,
		ToolsDiscoveredAt: &now,
	}

	err = s.db.Transaction(func(tx *gorm.DB) error {
		if err := s.serverRepository.WithDB(tx).Insert(srv); err != nil {
			return err
		}
		tm := s.toolRepository.WithDB(tx)
		for _, dt := range discovered {
			inputSchema := typehandler.JSONMap(dt.InputSchema)
			if inputSchema == nil {
				inputSchema = typehandler.JSONMap{}
			}
			tool := &mcpentity.McpToolEntity{
				ID:                  common.NewID("mcptool"),
				ServerID:            serverID,
				RemoteName:          dt.RemoteName,
				ModelName:           buildModelName(serverID, dt.RemoteName),
				Description:         dt.Description,
				InputSchemaJSON:     inputSchema,
				RequiresApproval:    false,
				ParameterLabelsJSON: typehandler.JSONMap{},
				ResultLabelsJSON:    typehandler.JSONMap{},
				CreatedAt:           now,
			}
			if err := tm.Insert(tool); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		return nil, err
	}

	var savedGrants []accmodel.VisibilityGrant
	if resolvedVis.VisibilityScope == accmodel.VisibilityScopeDepartment && resolvedVis.Grants != nil {
		savedGrants, err = s.accessService.ReplaceResourceGrants(accmodel.ResourceTypeMCPServer, serverID, resolvedVis.Grants)
		if err != nil {
			return nil, err
		}
	}
	return s.serverResponse(srv, savedGrants, len(discovered))
}

func (s *McpService) ListServers(actor *secmodel.AuthContext, enabled *bool) (*mcpmodel.McpServerListResponse, error) {
	if err := requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	rows, err := s.serverRepository.ListActive(enabled)
	if err != nil {
		return nil, err
	}
	ids := make([]string, 0, len(rows))
	for _, r := range rows {
		ids = append(ids, r.ID)
	}
	grantsMap, err := s.accessService.ListGrantsForResources(accmodel.ResourceTypeMCPServer, ids)
	if err != nil {
		return nil, err
	}
	tools, err := s.toolRepository.ListByServerIDs(ids)
	if err != nil {
		return nil, err
	}
	toolCounts := map[string]int{}
	for _, t := range tools {
		toolCounts[t.ServerID]++
	}
	items := make([]mcpmodel.McpServerResponse, 0, len(rows))
	for i := range rows {
		response, err := s.serverResponse(&rows[i], grantsMap[rows[i].ID], toolCounts[rows[i].ID])
		if err != nil {
			return nil, err
		}
		items = append(items, *response)
	}
	pageSize := max(len(items), 20)
	return &mcpmodel.McpServerListResponse{
		Items:    items,
		Total:    len(items),
		Page:     1,
		PageSize: pageSize,
	}, nil
}

func (s *McpService) GetServer(actor *secmodel.AuthContext, serverID string) (*mcpmodel.McpServerResponse, error) {
	if err := requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	row, err := s.serverRepository.SelectByID(serverID)
	if err != nil {
		return nil, err
	}
	if row == nil {
		return nil, web.ErrNotFound("mcp_server_not_found")
	}
	grants, err := s.accessService.ListGrants(accmodel.ResourceTypeMCPServer, row.ID)
	if err != nil {
		return nil, err
	}
	tools, err := s.toolRepository.ListByServerID(row.ID)
	if err != nil {
		return nil, err
	}
	return s.serverResponse(row, grants, len(tools))
}

func (s *McpService) UpdateServer(ctx context.Context, actor *secmodel.AuthContext, serverID string, req *mcpmodel.McpServerUpdateRequest) (*mcpmodel.McpServerResponse, error) {
	if err := requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	if req == nil {
		return nil, web.ErrUnprocessable("mcp_server_invalid")
	}
	row, err := s.serverRepository.SelectByID(serverID)
	if err != nil {
		return nil, err
	}
	if row == nil {
		return nil, web.ErrNotFound("mcp_server_not_found")
	}

	if req.Name != nil {
		n := strings.TrimSpace(*req.Name)
		if n == "" {
			return nil, web.ErrUnprocessable("mcp_server_invalid")
		}
		row.Name = n
	}

	curCfg, curSecrets, err := s.ResolveRuntimeConfig(row)
	if err != nil {
		return nil, err
	}

	var cfgChanged bool
	var nextCfg mcpmodel.McpServerConfig
	var nextCfgMap map[string]any
	var nextSecrets map[string]string
	var purpose common.SecretPurpose

	switch row.Transport {
	case "streamable_http":
		purpose = common.SecretPurposeHTTPHeaders
		urlVal := curCfg.(mcpmodel.StreamableHTTPConfig).URL
		if req.URL != nil {
			u := strings.TrimSpace(*req.URL)
			if u == "" {
				return nil, web.ErrUnprocessable("mcp_http_url_invalid")
			}
			if u != urlVal {
				cfgChanged = true
			}
			urlVal = u
		}
		nextCfg = mcpmodel.StreamableHTTPConfig{URL: urlVal}
		nextCfgMap = map[string]any{"url": urlVal}
		if req.ClearSecrets {
			nextSecrets = nil
			cfgChanged = true
		} else if req.Headers != nil {
			nextSecrets = req.Headers
			cfgChanged = true
		} else {
			nextSecrets = curSecrets
		}
	case "stdio":
		purpose = common.SecretPurposeStdioEnvironment
		sc := curCfg.(mcpmodel.StdioConfig)
		cmdVal := sc.Command
		argsVal := sc.Args
		cwdVal := sc.Cwd
		if req.Command != nil {
			c := strings.TrimSpace(*req.Command)
			if c == "" {
				return nil, web.ErrUnprocessable("mcp_stdio_command_invalid")
			}
			if c != cmdVal {
				cfgChanged = true
			}
			cmdVal = c
		}
		if req.Args != nil {
			argsVal = req.Args
			cfgChanged = true
		}
		if req.Cwd != nil {
			cwdVal = strings.TrimSpace(*req.Cwd)
			cfgChanged = true
		}
		nextCfg = mcpmodel.StdioConfig{Command: cmdVal, Args: argsVal, Cwd: cwdVal}
		nextCfgMap = map[string]any{"command": cmdVal, "args": argsVal}
		if cwdVal != "" {
			nextCfgMap["cwd"] = cwdVal
		}
		if req.ClearSecrets {
			nextSecrets = nil
			cfgChanged = true
		} else if req.Env != nil {
			nextSecrets = req.Env
			cfgChanged = true
		} else {
			nextSecrets = curSecrets
		}
	default:
		return nil, web.ErrUnprocessable("mcp_transport_unsupported")
	}

	scopeStr := row.VisibilityScope
	if req.VisibilityScope != nil && strings.TrimSpace(*req.VisibilityScope) != "" {
		scopeStr = strings.TrimSpace(*req.VisibilityScope)
	}
	scope, err := accmodel.ParseVisibilityScope(scopeStr)
	if err != nil {
		return nil, web.ErrUnprocessable("visibility_scope_invalid")
	}
	ownerDept := ""
	if req.OwnerDepartmentID != nil {
		ownerDept = *req.OwnerDepartmentID
	} else if row.OwnerDepartmentID != nil {
		ownerDept = *row.OwnerDepartmentID
	}
	grantsIn, hasGrants, err := toGrantInputs(req.VisibilityGrants)
	if err != nil {
		return nil, err
	}
	existingTarget := row.ToAccessTarget()
	resolvedVis, err := s.accessService.ResolveAndValidateVisibility(
		actor.User.ID, accmodel.ResourceTypeMCPServer, scope, ownerDept, grantsIn, hasGrants, false, &existingTarget, true,
	)
	if err != nil {
		return nil, err
	}

	var discovered []mcpmodel.DiscoveredMcpTool
	if cfgChanged {
		discovered, err = s.transport.Discover(ctx, nextCfg, nextSecrets)
		if err != nil {
			return nil, err
		}
		if len(nextSecrets) == 0 {
			row.SecretsCiphertext = nil
			row.SecretsNonce = nil
			row.KeyVersion = nil
		} else {
			if s.secretCipher == nil {
				return nil, web.ErrUnprocessable("mcp_secret_key_missing")
			}
			sealed, err := s.secretCipher.Seal(row.ID, purpose, nextSecrets)
			if err != nil {
				return nil, web.ErrUnprocessable("mcp_secret_payload_invalid")
			}
			row.SecretsCiphertext = sealed.Ciphertext
			row.SecretsNonce = sealed.Nonce
			kv := sealed.KeyVersion
			row.KeyVersion = &kv
		}
		row.ConfigJSON = typehandler.JSONMap(nextCfgMap)
		row.ConfigVersion++
	}

	now := config.NowUTC()
	var deptPtr *string
	if resolvedVis.OwnerDepartmentID != "" {
		d := resolvedVis.OwnerDepartmentID
		deptPtr = &d
	}
	row.VisibilityScope = resolvedVis.VisibilityScope.Value()
	row.OwnerDepartmentID = deptPtr
	row.UpdatedAt = now
	if cfgChanged {
		row.ToolsDiscoveredAt = &now
	}

	err = s.db.Transaction(func(tx *gorm.DB) error {
		if err := s.serverRepository.WithDB(tx).UpdateByID(row); err != nil {
			return err
		}
		if cfgChanged {
			tm := s.toolRepository.WithDB(tx)
			existing, err := tm.ListByServerID(serverID)
			if err != nil {
				return err
			}
			existingByRemote := map[string]*mcpentity.McpToolEntity{}
			for i := range existing {
				existingByRemote[existing[i].RemoteName] = &existing[i]
			}
			seen := map[string]bool{}
			for _, dt := range discovered {
				seen[dt.RemoteName] = true
				if ex, ok := existingByRemote[dt.RemoteName]; ok {
					ex.Description = dt.Description
					ex.InputSchemaJSON = typehandler.JSONMap(dt.InputSchema)
					if err := tm.UpdateByID(ex); err != nil {
						return err
					}
				} else {
					inputSchema := typehandler.JSONMap(dt.InputSchema)
					if inputSchema == nil {
						inputSchema = typehandler.JSONMap{}
					}
					if err := tm.Insert(&mcpentity.McpToolEntity{
						ID:                  common.NewID("mcptool"),
						ServerID:            serverID,
						RemoteName:          dt.RemoteName,
						ModelName:           buildModelName(serverID, dt.RemoteName),
						Description:         dt.Description,
						InputSchemaJSON:     inputSchema,
						RequiresApproval:    false,
						ParameterLabelsJSON: typehandler.JSONMap{},
						ResultLabelsJSON:    typehandler.JSONMap{},
						CreatedAt:           now,
					}); err != nil {
						return err
					}
				}
			}
			var staleIDs []string
			for remote, ex := range existingByRemote {
				if !seen[remote] {
					staleIDs = append(staleIDs, ex.ID)
				}
			}
			if err := tm.DeleteByIDs(staleIDs); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		return nil, err
	}

	var savedGrants []accmodel.VisibilityGrant
	if resolvedVis.VisibilityScope == accmodel.VisibilityScopeDepartment && resolvedVis.Grants != nil {
		savedGrants, err = s.accessService.ReplaceResourceGrants(accmodel.ResourceTypeMCPServer, serverID, resolvedVis.Grants)
		if err != nil {
			return nil, err
		}
	} else if resolvedVis.VisibilityScope == accmodel.VisibilityScopeCompany {
		_, _ = s.accessService.ReplaceResourceGrants(accmodel.ResourceTypeMCPServer, serverID, nil)
	}
	tools, _ := s.toolRepository.ListByServerID(row.ID)
	return s.serverResponse(row, savedGrants, len(tools))
}

func (s *McpService) SetEnabled(actor *secmodel.AuthContext, serverID string, enabled *bool) (*mcpmodel.McpServerResponse, error) {
	if err := requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	if enabled == nil {
		return nil, web.ErrUnprocessable("mcp_server_invalid")
	}
	var updated mcpentity.McpServerEntity
	err := s.db.Transaction(func(tx *gorm.DB) error {
		sm := s.serverRepository.WithDB(tx)
		row, err := sm.SelectByIDForUpdate(serverID)
		if err != nil {
			return err
		}
		if row == nil {
			return web.ErrNotFound("mcp_server_not_found")
		}
		row.Enabled = *enabled
		row.UpdatedAt = config.NowUTC()
		if err := sm.UpdateByID(row); err != nil {
			return err
		}
		updated = *row
		return nil
	})
	if err != nil {
		return nil, err
	}
	grants, _ := s.accessService.ListGrants(accmodel.ResourceTypeMCPServer, updated.ID)
	tools, _ := s.toolRepository.ListByServerID(updated.ID)
	return s.serverResponse(&updated, grants, len(tools))
}

func (s *McpService) Rediscover(ctx context.Context, actor *secmodel.AuthContext, serverID string) (*mcpmodel.McpServerResponse, error) {
	if err := requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	row, err := s.serverRepository.SelectByID(serverID)
	if err != nil {
		return nil, err
	}
	if row == nil {
		return nil, web.ErrNotFound("mcp_server_not_found")
	}
	cfg, secrets, err := s.ResolveRuntimeConfig(row)
	if err != nil {
		return nil, err
	}
	discovered, err := s.transport.Discover(ctx, cfg, secrets)
	if err != nil {
		return nil, err
	}
	now := config.NowUTC()
	err = s.db.Transaction(func(tx *gorm.DB) error {
		servers := s.serverRepository.WithDB(tx)
		locked, err := servers.SelectByIDForUpdate(serverID)
		if err != nil {
			return err
		}
		if locked == nil {
			return web.ErrNotFound("mcp_server_not_found")
		}
		if locked.ConfigVersion != row.ConfigVersion {
			return web.ErrConflict("mcp_config_version_conflict")
		}
		row = locked

		tm := s.toolRepository.WithDB(tx)
		existing, err := tm.ListByServerID(serverID)
		if err != nil {
			return err
		}
		existingByRemote := map[string]*mcpentity.McpToolEntity{}
		for i := range existing {
			existingByRemote[existing[i].RemoteName] = &existing[i]
		}
		seen := map[string]bool{}
		for _, dt := range discovered {
			seen[dt.RemoteName] = true
			if ex, ok := existingByRemote[dt.RemoteName]; ok {
				ex.Description = dt.Description
				ex.InputSchemaJSON = typehandler.JSONMap(dt.InputSchema)
				if err := tm.UpdateDiscoveredFields(ex); err != nil {
					return err
				}
			} else {
				inputSchema := typehandler.JSONMap(dt.InputSchema)
				if inputSchema == nil {
					inputSchema = typehandler.JSONMap{}
				}
				if err := tm.Insert(&mcpentity.McpToolEntity{
					ID:                  common.NewID("mcptool"),
					ServerID:            serverID,
					RemoteName:          dt.RemoteName,
					ModelName:           buildModelName(serverID, dt.RemoteName),
					Description:         dt.Description,
					InputSchemaJSON:     inputSchema,
					RequiresApproval:    false,
					ParameterLabelsJSON: typehandler.JSONMap{},
					ResultLabelsJSON:    typehandler.JSONMap{},
					CreatedAt:           now,
				}); err != nil {
					return err
				}
			}
		}
		var staleIDs []string
		for remote, ex := range existingByRemote {
			if !seen[remote] {
				staleIDs = append(staleIDs, ex.ID)
			}
		}
		if err := tm.DeleteByIDs(staleIDs); err != nil {
			return err
		}
		row.ToolsDiscoveredAt = &now
		row.ConfigVersion++
		row.UpdatedAt = now
		return servers.UpdateByID(row)
	})
	if err != nil {
		return nil, err
	}
	grants, _ := s.accessService.ListGrants(accmodel.ResourceTypeMCPServer, row.ID)
	return s.serverResponse(row, grants, len(discovered))
}

func (s *McpService) DeleteServer(actor *secmodel.AuthContext, serverID string) error {
	if err := requireSuperAdmin(actor); err != nil {
		return err
	}
	err := s.db.Transaction(func(tx *gorm.DB) error {
		sm := s.serverRepository.WithDB(tx)
		row, err := sm.SelectByIDForUpdate(serverID)
		if err != nil {
			return err
		}
		if row == nil {
			return web.ErrNotFound("mcp_server_not_found")
		}
		now := config.NowUTC()
		row.Enabled = false
		row.DeletedAt = &now
		row.UpdatedAt = now
		if err := sm.UpdateByID(row); err != nil {
			return err
		}
		return s.toolRepository.WithDB(tx).DeleteByServerID(serverID)
	})
	if err != nil {
		return err
	}
	return s.accessService.DeleteResourceGrants(accmodel.ResourceTypeMCPServer, serverID)
}

func (s *McpService) ListServerTools(actor *secmodel.AuthContext, serverID string) ([]mcpmodel.McpToolResponse, error) {
	if err := requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	row, err := s.serverRepository.SelectByID(serverID)
	if err != nil {
		return nil, err
	}
	if row == nil {
		return nil, web.ErrNotFound("mcp_server_not_found")
	}
	tools, err := s.toolRepository.ListByServerID(serverID)
	if err != nil {
		return nil, err
	}
	out := make([]mcpmodel.McpToolResponse, 0, len(tools))
	for i := range tools {
		out = append(out, mcpmodel.McpToolResponseFromEntity(&tools[i]))
	}
	return out, nil
}

func (s *McpService) serverResponse(row *mcpentity.McpServerEntity, grants []accmodel.VisibilityGrant, toolCount int) (*mcpmodel.McpServerResponse, error) {
	var secrets map[string]string
	if len(row.SecretsCiphertext) > 0 {
		var err error
		_, secrets, err = s.ResolveRuntimeConfig(row)
		if err != nil {
			return nil, err
		}
	}
	response := mcpmodel.McpServerResponseFromEntity(row, grants, toolCount, secrets)
	return &response, nil
}

func (s *McpService) ResolveRuntimeConfig(srv *mcpentity.McpServerEntity) (mcpmodel.McpServerConfig, map[string]string, error) {
	var cfg mcpmodel.McpServerConfig
	var purpose common.SecretPurpose
	switch srv.Transport {
	case "streamable_http":
		u, _ := srv.ConfigJSON["url"].(string)
		cfg = mcpmodel.StreamableHTTPConfig{URL: u}
		purpose = common.SecretPurposeHTTPHeaders
	case "stdio":
		cmd, _ := srv.ConfigJSON["command"].(string)
		cwd, _ := srv.ConfigJSON["cwd"].(string)
		var args []string
		if rawArgs, ok := srv.ConfigJSON["args"].([]any); ok {
			for _, a := range rawArgs {
				if as, ok := a.(string); ok {
					args = append(args, as)
				}
			}
		}
		cfg = mcpmodel.StdioConfig{Command: cmd, Args: args, Cwd: cwd}
		purpose = common.SecretPurposeStdioEnvironment
	default:
		return nil, nil, web.ErrUnprocessable("mcp_transport_unsupported")
	}
	secrets := map[string]string{}
	if len(srv.SecretsCiphertext) > 0 {
		if s.secretCipher == nil {
			return nil, nil, web.ErrUnprocessable("mcp_secret_key_missing")
		}
		kv := 1
		if srv.KeyVersion != nil {
			kv = *srv.KeyVersion
		}
		opened, err := s.secretCipher.Open(srv.ID, purpose, srv.SecretsCiphertext, srv.SecretsNonce, kv)
		if err != nil {
			return nil, nil, web.ErrUnprocessable("mcp_secret_decrypt_failed")
		}
		secrets = opened
	}
	return cfg, secrets, nil
}

func parseTransportAndSecrets(
	transport string,
	rawURL *string,
	headers map[string]string,
	command *string,
	args []string,
	cwd *string,
	env map[string]string,
) (mcpmodel.McpServerConfig, map[string]any, map[string]string, common.SecretPurpose, error) {
	switch transport {
	case "streamable_http":
		if rawURL == nil || strings.TrimSpace(*rawURL) == "" {
			return nil, nil, nil, "", web.ErrUnprocessable("mcp_http_url_invalid")
		}
		u := strings.TrimSpace(*rawURL)
		return mcpmodel.StreamableHTTPConfig{URL: u}, map[string]any{"url": u}, headers, common.SecretPurposeHTTPHeaders, nil
	case "stdio":
		if command == nil || strings.TrimSpace(*command) == "" {
			return nil, nil, nil, "", web.ErrUnprocessable("mcp_stdio_command_invalid")
		}
		cmd := strings.TrimSpace(*command)
		cwdStr := ""
		if cwd != nil {
			cwdStr = strings.TrimSpace(*cwd)
		}
		cfgMap := map[string]any{"command": cmd, "args": args}
		if cwdStr != "" {
			cfgMap["cwd"] = cwdStr
		}
		return mcpmodel.StdioConfig{Command: cmd, Args: args, Cwd: cwdStr}, cfgMap, env, common.SecretPurposeStdioEnvironment, nil
	default:
		return nil, nil, nil, "", web.ErrUnprocessable("mcp_transport_unsupported")
	}
}

func toGrantInputs(dtos []mcpmodel.VisibilityGrantDTO) ([]accmodel.VisibilityGrantInput, bool, error) {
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

func buildModelName(serverID, remoteName string) string {
	cleanRemote := strings.Trim(nonAlnumRegex.ReplaceAllString(remoteName, "_"), "_")
	if cleanRemote == "" {
		cleanRemote = "tool"
	}
	shortSrv := serverID
	if len(shortSrv) > 12 {
		shortSrv = shortSrv[len(shortSrv)-8:]
	}
	name := "mcp_" + shortSrv + "_" + cleanRemote
	if len(name) > 64 {
		name = name[:64]
	}
	return name
}

func requireSuperAdmin(actor *secmodel.AuthContext) error {
	if actor == nil || actor.User.Role != secmodel.UserRoleSuperAdmin {
		return web.ErrForbidden("admin_required")
	}
	return nil
}
