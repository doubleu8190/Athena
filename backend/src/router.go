package main

import (
	authapi "athena-golang/src/auth/api"
	fileapi "athena-golang/src/file/api"
	knowledgeapi "athena-golang/src/knowledge/api"
	llmapi "athena-golang/src/llm/api"
	mcpapi "athena-golang/src/mcp/api"
	messageapi "athena-golang/src/message/api"
	orgapi "athena-golang/src/org/api"
	preferenceapi "athena-golang/src/preference/api"
	projectapi "athena-golang/src/project/api"
	runapi "athena-golang/src/run/api"
	"athena-golang/src/security/filter"
	sessionapi "athena-golang/src/session/api"
	skillapi "athena-golang/src/skill/api"
	subagentapi "athena-golang/src/subagent/api"
	systempromptapi "athena-golang/src/systemprompt/api"
	toolapi "athena-golang/src/tool/api"
	"athena-golang/src/web"
	"github.com/gin-gonic/gin"

	"athena-golang/src/auth/service"
	"athena-golang/src/file/service"
	"athena-golang/src/knowledge/service"
	"athena-golang/src/llm/service"
	"athena-golang/src/message/service"
	"athena-golang/src/org/service"
	"athena-golang/src/preference/service"
	"athena-golang/src/project/service"
	"athena-golang/src/run/service"
	"athena-golang/src/session/service"
	"athena-golang/src/skill/service"
	"athena-golang/src/subagent/service"
	"athena-golang/src/systemprompt/service"
	"athena-golang/src/tool/service"
)

// RouterDeps 聚合 HTTP 路由所需的全部业务服务与安全配置。
type RouterDeps struct {
	AuthService             *auth.AuthService
	OrgService              *org.OrgService
	SystemPromptService     *systemprompt.SystemPromptService
	PreferenceService       *preference.PreferenceService
	LLMService              *llm.ModelProfileService
	ProjectService          *project.ProjectService
	SessionService          *session.SessionService
	MessageService          *message.MessageService
	SessionFileService      *file.SessionFileService
	ToolManager             *tool.ToolManager
	SkillService            *skill.SkillService
	SubagentService         *subagent.SubagentService
	KnowledgeService        *knowledge.KnowledgeService
	ProjectKnowledgeService *knowledge.ProjectKnowledgeService
	RunService              *run.RunService
	RunStreamService        *run.RunStreamService
	CookieConfig            authapi.AuthCookieConfig
	PublicOrigin            string
}

// NewRouterWithDeps 装配完整中间件链与业务路由。
func NewRouterWithDeps(deps RouterDeps) *gin.Engine {
	r := gin.New()
	r.Use(gin.Recovery())
	r.Use(filter.AuthPrecheckMiddleware(deps.AuthService, deps.CookieConfig.Name, deps.PublicOrigin))
	r.Use(filter.UploadAdmissionMiddleware())

	web.RegisterHealthRoutes(r)
	if deps.AuthService != nil {
		authapi.RegisterAuthRoutes(r, deps.AuthService, deps.CookieConfig)
	}
	if deps.OrgService != nil {
		orgapi.RegisterOrgAdminRoutes(r, deps.OrgService)
	}
	if deps.SystemPromptService != nil {
		systempromptapi.RegisterSystemPromptRoutes(r, deps.SystemPromptService)
	}
	if deps.PreferenceService != nil {
		preferenceapi.RegisterPreferenceRoutes(r, deps.PreferenceService)
	}
	if deps.LLMService != nil {
		llmapi.RegisterLLMRoutes(r, deps.LLMService)
	}
	projectapi.RegisterProjectRoutes(r, deps.ProjectService)
	sessionapi.RegisterSessionRoutes(r, deps.SessionService)
	messageapi.RegisterMessageRoutes(r, deps.MessageService)
	if deps.SessionFileService != nil {
		fileapi.RegisterSessionFileRoutes(r, deps.SessionFileService)
	}
	if deps.ToolManager != nil {
		mcpapi.RegisterMCPRoutes(r, deps.ToolManager)
		toolapi.RegisterToolRoutes(r, deps.ToolManager)
	}
	if deps.SkillService != nil {
		skillapi.RegisterSkillRoutes(r, deps.SkillService)
	}
	if deps.SubagentService != nil {
		subagentapi.RegisterSubagentRoutes(r, deps.SubagentService)
	}
	if deps.KnowledgeService != nil {
		knowledgeapi.RegisterKnowledgeRoutes(r, deps.KnowledgeService, deps.ProjectKnowledgeService)
	}
	if deps.RunService != nil {
		runapi.RegisterRunRoutes(r, deps.RunService, deps.RunStreamService, deps.CookieConfig.Name)
	}
	return r
}
