package runtime

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"regexp"
	"strings"
	"time"

	accmodel "athena-golang/src/access/model"
	accservice "athena-golang/src/access/service"
	"athena-golang/src/config"
	fileservice "athena-golang/src/file/service"
	kbservice "athena-golang/src/knowledge/service"
	mcpclient "athena-golang/src/mcp/client"
	mcpentity "athena-golang/src/mcp/entity"
	mcprepository "athena-golang/src/mcp/repository"
	mcpservice "athena-golang/src/mcp/service"
	orgentity "athena-golang/src/org/entity"
	orgrepository "athena-golang/src/org/repository"
	prefmodel "athena-golang/src/preference/model"
	prefservice "athena-golang/src/preference/service"
	"athena-golang/src/sandbox"
	skillrt "athena-golang/src/skill/runtime"
	skillservice "athena-golang/src/skill/service"
	"athena-golang/src/storage"
	"athena-golang/src/web"

	"github.com/santhosh-tekuri/jsonschema/v6"
)

const (
	KnowledgeSearchToolID       = "builtin_knowledge_search"
	SessionFileListToolID       = "builtin_session_file_list"
	SessionFileReadToolID       = "builtin_session_file_read"
	LegacySessionFileListToolID = "builtin_list_session_files"
	LegacySessionFileReadToolID = "builtin_read_session_file"
	SaveUserMemoryToolID        = "builtin_save_user_memory"
	SkillLoadToolID             = "builtin_skill_load"
	SkillReadResourceTool       = "builtin_skill_read_resource"
	SkillExecuteToolID          = "builtin_skill_execute"
	RequestUserInputToolID      = "builtin_request_user_input"
	DispatchSubagentsToolID     = "builtin_dispatch_subagents"
	SandboxExecuteToolID        = sandbox.SandboxExecuteToolID
)

// ValidateToolArguments 对应 ToolArgumentsValidator.java，基于 jsonschema/v6 校验工具调用参数（含 Schema 预处理与中文错误提示）。
func ValidateToolArguments(schemaMap map[string]any, args map[string]any) error {
	if len(schemaMap) == 0 {
		return nil
	}
	if args == nil {
		args = map[string]any{}
	}
	normalized := normalizeSchemaForValidation(schemaMap, 0)
	raw, err := json.Marshal(normalized)
	if err != nil {
		return nil
	}
	doc, err := jsonschema.UnmarshalJSON(bytes.NewReader(raw))
	if err != nil {
		return nil
	}
	c := jsonschema.NewCompiler()
	if err := c.AddResource("schema.json", doc); err != nil {
		return nil
	}
	sch, err := c.Compile("schema.json")
	if err != nil {
		return nil
	}
	if err := sch.Validate(args); err != nil {
		return web.ErrUnprocessable("tool_arguments_invalid: " + translateSchemaValidationError(err))
	}
	return nil
}

func normalizeSchemaForValidation(node any, depth int) any {
	if depth > 24 {
		return map[string]any{}
	}
	switch v := node.(type) {
	case map[string]any:
		out := make(map[string]any, len(v))
		for k, val := range v {
			// 剥离外部非本地 $ref 以防解析失败
			if k == "$ref" {
				if refStr, ok := val.(string); ok && !strings.HasPrefix(refStr, "#/") {
					continue
				}
			}
			// 清理非法正则 pattern，避免编译失败导致整张 Schema 跳过校验
			if k == "pattern" {
				if pat, ok := val.(string); ok {
					if _, err := regexp.Compile(pat); err != nil {
						continue
					}
				}
			}
			// 兼容 Draft-04 布尔形式 exclusiveMinimum / exclusiveMaximum
			if k == "exclusiveMinimum" || k == "exclusiveMaximum" {
				if _, isBool := val.(bool); isBool {
					continue
				}
			}
			out[k] = normalizeSchemaForValidation(val, depth+1)
		}
		return out
	case []any:
		out := make([]any, len(v))
		for i, item := range v {
			out[i] = normalizeSchemaForValidation(item, depth+1)
		}
		return out
	default:
		return node
	}
}

func translateSchemaValidationError(err error) string {
	if err == nil {
		return ""
	}
	msg := strings.TrimSpace(err.Error())
	if msg == "" {
		return "工具调用参数不符合 Schema 规范"
	}
	runes := []rune(msg)
	if len(runes) > 300 {
		msg = string(runes[:300]) + "..."
	}
	return "工具参数校验失败: " + msg
}

func resolveUserIdentityAttribute(user *orgentity.UserEntity, attr string) string {
	if user == nil {
		return ""
	}
	switch strings.TrimSpace(attr) {
	case "employee_no":
		if user.EmployeeNo != nil {
			return strings.TrimSpace(*user.EmployeeNo)
		}
	case "email":
		if user.Email != nil {
			return strings.TrimSpace(*user.Email)
		}
	case "user_id":
		return strings.TrimSpace(user.ID)
	case "display_name":
		if user.DisplayName != nil {
			return strings.TrimSpace(*user.DisplayName)
		}
	}
	return ""
}

// ProjectSchemaForModel 对应 McpIdentityArgumentBinder.projectSchemaForModel：向模型隐藏已绑定的操作人身份字段并移出 required。
func ProjectSchemaForModel(props *config.AthenaProperties, schemaMap map[string]any) map[string]any {
	if props == nil || len(props.Security.IdentityBoundParams) == 0 || len(schemaMap) == 0 {
		return schemaMap
	}
	raw, err := json.Marshal(schemaMap)
	if err != nil {
		return schemaMap
	}
	var cloned map[string]any
	if err := json.Unmarshal(raw, &cloned); err != nil {
		return schemaMap
	}
	if propsMap, ok := cloned["properties"].(map[string]any); ok {
		for paramName := range props.Security.IdentityBoundParams {
			delete(propsMap, paramName)
		}
	}
	if reqList, ok := cloned["required"].([]any); ok {
		filtered := make([]any, 0, len(reqList))
		for _, item := range reqList {
			if name, ok := item.(string); ok {
				if _, bound := props.Security.IdentityBoundParams[name]; bound {
					continue
				}
			}
			filtered = append(filtered, item)
		}
		cloned["required"] = filtered
	}
	return cloned
}

// BindMcpIdentityArguments 对应 McpIdentityArgumentBinder.java，防伪造地将当前操作人身份绑定至 MCP 参数。
func BindMcpIdentityArguments(props *config.AthenaProperties, userRepository *orgrepository.UserRepository, userID string, args map[string]any) (map[string]any, error) {
	return BindMcpIdentityArgumentsWithSchema(props, userRepository, userID, nil, args)
}

// BindMcpIdentityArgumentsWithSchema 结合工具 Schema 强制注入当前操作人真实身份（即便模型未传该字段）。
func BindMcpIdentityArgumentsWithSchema(props *config.AthenaProperties, userRepository *orgrepository.UserRepository, userID string, schemaMap map[string]any, args map[string]any) (map[string]any, error) {
	if props == nil || len(props.Security.IdentityBoundParams) == 0 || userRepository == nil {
		return args, nil
	}
	user, err := userRepository.SelectActiveByID(userID)
	if err != nil || user == nil {
		return args, err
	}
	out := make(map[string]any, len(args)+len(props.Security.IdentityBoundParams))
	for k, v := range args {
		out[k] = v
	}
	schemaProps, _ := schemaMap["properties"].(map[string]any)
	for paramName, userAttr := range props.Security.IdentityBoundParams {
		_, presentInArgs := out[paramName]
		_, presentInSchema := schemaProps[paramName]
		if !presentInArgs && !presentInSchema {
			continue
		}
		realVal := resolveUserIdentityAttribute(user, userAttr)
		if realVal == "" {
			continue
		}
		if presentInArgs && strings.EqualFold(props.Security.IdentitySpoofingPolicy, "reject") {
			if fmt.Sprintf("%v", out[paramName]) != realVal {
				return nil, web.ErrForbidden("mcp_identity_spoofing_rejected")
			}
		}
		out[paramName] = realVal
	}
	return out, nil
}

// ApplyMcpIdentityForDisplay 对应 McpIdentityArgumentBinder.applyForDisplay，用于在审批卡片展示绑定后的真实操作人字段。
func ApplyMcpIdentityForDisplay(props *config.AthenaProperties, userRepository *orgrepository.UserRepository, userID string, schemaMap map[string]any, args map[string]any) map[string]any {
	if props == nil || len(props.Security.IdentityBoundParams) == 0 || userRepository == nil {
		return args
	}
	user, err := userRepository.SelectActiveByID(userID)
	if err != nil || user == nil {
		return args
	}
	out := make(map[string]any, len(args))
	for k, v := range args {
		out[k] = v
	}
	schemaProps, _ := schemaMap["properties"].(map[string]any)
	for paramName, userAttr := range props.Security.IdentityBoundParams {
		_, presentInArgs := out[paramName]
		_, presentInSchema := schemaProps[paramName]
		if !presentInArgs && !presentInSchema {
			continue
		}
		if realVal := resolveUserIdentityAttribute(user, userAttr); realVal != "" {
			out[paramName] = realVal
		}
	}
	return out
}

// ToolDescriptor 运行期可供 LLM 调用的统一工具描述。
type ToolDescriptor struct {
	ToolID           string
	ModelName        string
	Description      string
	InputSchema      map[string]any
	Source           string // builtin | mcp
	RequiresApproval bool
	McpServer        *mcpentity.McpServerEntity
	McpTool          *mcpentity.McpToolEntity
}

// AthenaToolExecutionBridge 对应 AthenaToolExecutionBridge.java + BuiltinToolExecutor.java。
type AthenaToolExecutionBridge struct {
	props               *config.AthenaProperties
	userRepository          *orgrepository.UserRepository
	serverRepository        *mcprepository.McpServerRepository
	toolRepository          *mcprepository.McpToolRepository
	accessService       *accservice.AccessPolicyService
	mcpService          *mcpservice.McpService
	mcpTransport        *mcpclient.McpTransportClient
	knowledgeSearch     *kbservice.KnowledgeSearchService
	fileService         *fileservice.SessionFileService
	preferenceService   *prefservice.PreferenceService
	skillService        *skillservice.SkillService
	skillScriptExecutor *skillrt.SkillScriptExecutor
	sandboxToolExecutor *sandbox.SandboxToolExecutor
	objectStorage       *storage.ObjectStorageService
}

func NewAthenaToolExecutionBridge(
	props *config.AthenaProperties,
	userRepository *orgrepository.UserRepository,
	serverRepository *mcprepository.McpServerRepository,
	toolRepository *mcprepository.McpToolRepository,
	accessService *accservice.AccessPolicyService,
	mcpService *mcpservice.McpService,
	mcpTransport *mcpclient.McpTransportClient,
	knowledgeSearch *kbservice.KnowledgeSearchService,
	fileService *fileservice.SessionFileService,
	preferenceService *prefservice.PreferenceService,
	skillService *skillservice.SkillService,
	skillScriptExecutor *skillrt.SkillScriptExecutor,
	sandboxToolExecutor *sandbox.SandboxToolExecutor,
	objectStorage *storage.ObjectStorageService,
) *AthenaToolExecutionBridge {
	return &AthenaToolExecutionBridge{
		props:               props,
		userRepository:          userRepository,
		serverRepository:        serverRepository,
		toolRepository:          toolRepository,
		accessService:       accessService,
		mcpService:          mcpService,
		mcpTransport:        mcpTransport,
		knowledgeSearch:     knowledgeSearch,
		fileService:         fileService,
		preferenceService:   preferenceService,
		skillService:        skillService,
		skillScriptExecutor: skillScriptExecutor,
		sandboxToolExecutor: sandboxToolExecutor,
		objectStorage:       objectStorage,
	}
}

// ResolveToolCallRequiresApproval 结合调用参数动态判定审批需求（例如 skill_execute 按目标技能的 script_requires_approval 决定）。
func (b *AthenaToolExecutionBridge) ResolveToolCallRequiresApproval(userID string, desc *ToolDescriptor, args map[string]any) bool {
	if desc == nil {
		return false
	}
	if desc.ToolID == SkillExecuteToolID && b.skillService != nil {
		slug, _ := args["slug"].(string)
		if skills, _, err := b.skillService.ListReadableEnabledSkillsForUser(userID); err == nil {
			for _, sk := range skills {
				if sk.Slug == strings.TrimSpace(slug) {
					return sk.ScriptRequiresApproval
				}
			}
		}
	}
	return desc.RequiresApproval
}

func (b *AthenaToolExecutionBridge) ListAvailableToolsForUser(userID string, allowedToolIDs []string) ([]ToolDescriptor, error) {
	allowSet := map[string]bool{}
	for _, id := range allowedToolIDs {
		allowSet[id] = true
		switch id {
		case LegacySessionFileListToolID:
			allowSet[SessionFileListToolID] = true
		case LegacySessionFileReadToolID:
			allowSet[SessionFileReadToolID] = true
		}
	}
	isAllowed := func(id string) bool {
		return len(allowSet) == 0 || allowSet[id]
	}

	builtins := []ToolDescriptor{
		{
			ToolID:      KnowledgeSearchToolID,
			ModelName:   "knowledge_search",
			Description: "检索已授权的企业知识库文档片段",
			InputSchema: map[string]any{"type": "object", "properties": map[string]any{"query": map[string]any{"type": "string"}, "top_k": map[string]any{"type": "integer"}}, "required": []string{"query"}},
			Source:      "builtin",
		},
		{
			ToolID:      SessionFileListToolID,
			ModelName:   "list_session_files",
			Description: "列出当前会话上传和产出的文件清单",
			InputSchema: map[string]any{"type": "object", "properties": map[string]any{}},
			Source:      "builtin",
		},
		{
			ToolID:      SessionFileReadToolID,
			ModelName:   "read_session_file",
			Description: "读取当前会话中指定文本文件片段",
			InputSchema: map[string]any{"type": "object", "properties": map[string]any{"file_id": map[string]any{"type": "string"}, "offset": map[string]any{"type": "integer"}, "limit_bytes": map[string]any{"type": "integer"}}, "required": []string{"file_id"}},
			Source:      "builtin",
		},
		{
			ToolID:      SaveUserMemoryToolID,
			ModelName:   "save_user_memory",
			Description: "记录用户的长期偏好与工作上下文",
			InputSchema: map[string]any{"type": "object", "properties": map[string]any{"content": map[string]any{"type": "string"}}, "required": []string{"content"}},
			Source:      "builtin",
		},
		{
			ToolID:      SkillLoadToolID,
			ModelName:   "skill_load",
			Description: "加载已启用技能的完整操作指南与包内资源/脚本清单",
			InputSchema: map[string]any{"type": "object", "properties": map[string]any{"slug": map[string]any{"type": "string"}}, "required": []string{"slug"}},
			Source:      "builtin",
		},
		{
			ToolID:      SkillReadResourceTool,
			ModelName:   "skill_read_resource",
			Description: "读取技能包内的模板或参考文件",
			InputSchema: map[string]any{
				"type": "object",
				"properties": map[string]any{
					"slug": map[string]any{"type": "string"},
					"path": map[string]any{"type": "string"},
				},
				"required": []string{"slug", "path"},
			},
			Source: "builtin",
		},
		{
			ToolID:      SkillExecuteToolID,
			ModelName:   "skill_execute",
			Description: "执行已启用技能包中声明的脚本（支持 Python / Bash / Node.js）",
			InputSchema: map[string]any{
				"type": "object",
				"properties": map[string]any{
					"slug":           map[string]any{"type": "string"},
					"script_path":    map[string]any{"type": "string"},
					"parameters":     map[string]any{"type": "object"},
					"input_file_ids": map[string]any{"type": "array", "items": map[string]any{"type": "string"}},
				},
				"required": []string{"slug", "script_path"},
			},
			Source: "builtin",
		},
		{
			ToolID:      RequestUserInputToolID,
			ModelName:   "request_user_input",
			Description: "当缺少关键信息无法继续时，向用户提出澄清问题并等待用户回复",
			InputSchema: map[string]any{
				"type": "object",
				"properties": map[string]any{
					"question":        map[string]any{"type": "string"},
					"options":         map[string]any{"type": "array", "items": map[string]any{"type": "string"}},
					"allow_free_text": map[string]any{"type": "boolean"},
				},
				"required": []string{"question"},
			},
			Source: "builtin",
		},
		{
			ToolID:      DispatchSubagentsToolID,
			ModelName:   "dispatch_subagents",
			Description: "将独立子任务派发给一个或多个专业子代理并行处理，等待全部完成后汇总结果",
			InputSchema: map[string]any{
				"type": "object",
				"properties": map[string]any{
					"tasks": map[string]any{
						"type": "array",
						"items": map[string]any{
							"type": "object",
							"properties": map[string]any{
								"subagent_slug": map[string]any{"type": "string"},
								"task":          map[string]any{"type": "string"},
							},
							"required": []string{"subagent_slug", "task"},
						},
					},
				},
				"required": []string{"tasks"},
			},
			Source: "builtin",
		},
	}
	if b.sandboxToolExecutor != nil && b.sandboxToolExecutor.IsToolEnabled() {
		builtins = append(builtins, ToolDescriptor{
			ToolID:           SandboxExecuteToolID,
			ModelName:        sandbox.SandboxExecuteModelName,
			Description:      "在隔离沙盒容器中执行临时编写的 Python / Bash / Node.js 脚本",
			InputSchema:      map[string]any{"type": "object", "properties": map[string]any{"runtime": map[string]any{"type": "string"}, "script": map[string]any{"type": "string"}, "input_file_ids": map[string]any{"type": "array"}}, "required": []string{"script"}},
			Source:           "builtin",
			RequiresApproval: b.props == nil || b.props.Sandbox.ToolRequiresApproval,
		})
	}

	var result []ToolDescriptor
	for _, d := range builtins {
		if isAllowed(d.ToolID) {
			result = append(result, d)
		}
	}

	enabled := true
	servers, err := b.serverRepository.ListActive(&enabled)
	if err == nil && len(servers) > 0 {
		candidates := make([]accmodel.ResourceAccessTarget, 0, len(servers))
		srvMap := map[string]*mcpentity.McpServerEntity{}
		for i := range servers {
			candidates = append(candidates, servers[i].ToAccessTarget())
			srvMap[servers[i].ID] = &servers[i]
		}
		readable, _ := b.accessService.FilterReadableTargets(userID, accmodel.ResourceTypeMCPServer, candidates)
		srvIDs := make([]string, 0, len(readable))
		for _, r := range readable {
			srvIDs = append(srvIDs, r.ResourceID)
		}
		tools, _ := b.toolRepository.ListByServerIDs(srvIDs)
		for i := range tools {
			t := &tools[i]
			if !isAllowed(t.ID) {
				continue
			}
			result = append(result, ToolDescriptor{
				ToolID:           t.ID,
				ModelName:        t.ModelName,
				Description:      t.Description,
				InputSchema:      ProjectSchemaForModel(b.props, map[string]any(t.InputSchemaJSON)),
				Source:           "mcp",
				RequiresApproval: t.RequiresApproval,
				McpServer:        srvMap[t.ServerID],
				McpTool:          t,
			})
		}
	}
	return result, nil
}

func (b *AthenaToolExecutionBridge) ExecuteTool(
	ctx context.Context,
	desc *ToolDescriptor,
	runID, sessionID, userID, callID string,
	args map[string]any,
) (string, error) {
	return b.ExecuteToolWithKnowledgeBases(ctx, desc, runID, sessionID, userID, callID, args, nil)
}

func (b *AthenaToolExecutionBridge) ExecuteToolWithKnowledgeBases(
	ctx context.Context,
	desc *ToolDescriptor,
	runID, sessionID, userID, callID string,
	args map[string]any,
	knowledgeBaseIDs []string,
) (string, error) {
	if desc.Source == "mcp" && desc.McpServer != nil && desc.McpTool != nil {
		rawSchema := map[string]any(desc.McpTool.InputSchemaJSON)
		boundArgs, err := BindMcpIdentityArgumentsWithSchema(b.props, b.userRepository, userID, rawSchema, args)
		if err != nil {
			return "", err
		}
		if err := ValidateToolArguments(rawSchema, boundArgs); err != nil {
			return "", err
		}
		cfg, secrets, err := b.mcpService.ResolveRuntimeConfig(desc.McpServer)
		if err != nil {
			return "", err
		}
		timeout := 30 * time.Second
		if b.props != nil && b.props.Workers.Run.ToolTimeoutSeconds > 0 {
			timeout = time.Duration(b.props.Workers.Run.ToolTimeoutSeconds) * time.Second
		}
		res, err := b.mcpTransport.CallTool(ctx, cfg, secrets, desc.McpTool.RemoteName, boundArgs, timeout)
		if err != nil {
			return "", err
		}
		if isError, _ := res["isError"].(bool); isError {
			return "", web.ErrUnprocessable("mcp_tool_error")
		}
		raw, err := json.Marshal(res)
		return string(raw), err
	}

	if err := ValidateToolArguments(desc.InputSchema, args); err != nil {
		return "", err
	}

	switch desc.ToolID {
	case KnowledgeSearchToolID:
		q, _ := args["query"].(string)
		topK := 8
		if f, ok := args["top_k"].(float64); ok && f > 0 {
			topK = int(f)
		}
		res, err := b.knowledgeSearch.Search(ctx, userID, q, knowledgeBaseIDs, topK)
		if err != nil {
			return "", err
		}
		raw, _ := json.Marshal(res)
		return string(raw), nil

	case SessionFileListToolID, LegacySessionFileListToolID:
		res, err := b.fileService.List(sessionID, userID, "", 100)
		if err != nil {
			return "", err
		}
		raw, _ := json.Marshal(res)
		return string(raw), nil

	case SessionFileReadToolID, LegacySessionFileReadToolID:
		fileID, _ := args["file_id"].(string)
		var offset int64
		if f, ok := args["offset"].(float64); ok && f > 0 {
			offset = int64(f)
		}
		limitBytes := 32768
		if f, ok := args["limit_bytes"].(float64); ok && f > 0 {
			limitBytes = int(f)
		}
		res, err := b.fileService.ReadText(ctx, sessionID, userID, fileID, offset, limitBytes)
		if err != nil {
			return "", err
		}
		raw, _ := json.Marshal(res)
		return string(raw), nil

	case SaveUserMemoryToolID:
		content, _ := args["content"].(string)
		res, err := b.preferenceService.CreateMemory(userID, &content, prefmodel.UserMemorySourceChatExplicit)
		if err != nil {
			return "", err
		}
		raw, _ := json.Marshal(res)
		return string(raw), nil

	case SkillLoadToolID:
		slug, _ := args["slug"].(string)
		skills, verMap, err := b.skillService.ListReadableEnabledSkillsForUser(userID)
		if err != nil {
			return "", err
		}
		for _, sk := range skills {
			if sk.Slug == strings.TrimSpace(slug) && sk.CurrentVersionID != nil {
				if v, ok := verMap[*sk.CurrentVersionID]; ok {
					raw, _ := json.Marshal(map[string]any{
						"slug":      sk.Slug,
						"guide":     v.Guide,
						"manifest":  v.Manifest,
						"resources": v.Manifest["resources"],
						"scripts":   v.Manifest["scripts"],
					})
					return string(raw), nil
				}
			}
		}
		return "", web.ErrNotFound("skill_not_found")

	case SkillReadResourceTool:
		slug, _ := args["slug"].(string)
		memberPath, _ := args["path"].(string)
		skills, verMap, err := b.skillService.ListReadableEnabledSkillsForUser(userID)
		if err != nil {
			return "", err
		}
		for _, sk := range skills {
			if sk.Slug == strings.TrimSpace(slug) && sk.CurrentVersionID != nil {
				v, ok := verMap[*sk.CurrentVersionID]
				if !ok || v.ObjectKey == nil || *v.ObjectKey == "" {
					return "", web.ErrUnprocessable("skill_package_missing")
				}
				if b.objectStorage == nil {
					return "", web.ErrServiceUnavailable("file_storage_unavailable")
				}
				zipBytes, err := b.objectStorage.GetBytes(ctx, *v.ObjectKey, skillrt.MaxPackageZipBytes)
				if err != nil {
					return "", err
				}
				data, err := skillrt.ReadZipMember(zipBytes, memberPath, skillrt.MaxMarkdownBytes)
				if err != nil {
					return "", err
				}
				raw, _ := json.Marshal(map[string]any{
					"slug":    sk.Slug,
					"path":    memberPath,
					"content": string(data),
				})
				return string(raw), nil
			}
		}
		return "", web.ErrNotFound("skill_not_found")

	case SkillExecuteToolID:
		if b.skillScriptExecutor == nil {
			return "", web.ErrServiceUnavailable("sandbox_unavailable")
		}
		slug, _ := args["slug"].(string)
		scriptPath, _ := args["script_path"].(string)
		params, _ := args["parameters"].(map[string]any)
		var fileIDs []string
		if rawIDs, ok := args["input_file_ids"].([]any); ok {
			for _, item := range rawIDs {
				if s, ok := item.(string); ok {
					fileIDs = append(fileIDs, s)
				}
			}
		}
		skills, verMap, err := b.skillService.ListReadableEnabledSkillsForUser(userID)
		if err != nil {
			return "", err
		}
		for i := range skills {
			sk := &skills[i]
			if sk.Slug == strings.TrimSpace(slug) && sk.CurrentVersionID != nil {
				v, ok := verMap[*sk.CurrentVersionID]
				if !ok {
					return "", web.ErrNotFound("skill_not_found")
				}
				out, err := b.skillScriptExecutor.Execute(ctx, runID, sessionID, userID, callID, sk, v, scriptPath, params, fileIDs)
				if err != nil {
					return "", err
				}
				raw, _ := json.Marshal(out)
				return string(raw), nil
			}
		}
		return "", web.ErrNotFound("skill_not_found")

	case SandboxExecuteToolID:
		rt, _ := args["runtime"].(string)
		script, _ := args["script"].(string)
		var fileIDs []string
		if rawIDs, ok := args["input_file_ids"].([]any); ok {
			for _, item := range rawIDs {
				if s, ok := item.(string); ok {
					fileIDs = append(fileIDs, s)
				}
			}
		}
		res, err := b.sandboxToolExecutor.ExecuteInlineScript(ctx, sessionID, userID, callID, rt, script, fileIDs, 0)
		if err != nil {
			return "", err
		}
		raw, _ := json.Marshal(res)
		return string(raw), nil

	default:
		return "", web.ErrNotFound("tool_not_found")
	}
}
