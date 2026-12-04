package config

import (
	accessentity "athena-golang/src/access/entity"
	authentity "athena-golang/src/auth/entity"
	fileentity "athena-golang/src/file/entity"
	knowledgeentity "athena-golang/src/knowledge/entity"
	llmentity "athena-golang/src/llm/entity"
	mcpentity "athena-golang/src/mcp/entity"
	messageentity "athena-golang/src/message/entity"
	orgentity "athena-golang/src/org/entity"
	preferenceentity "athena-golang/src/preference/entity"
	projectentity "athena-golang/src/project/entity"
	runentity "athena-golang/src/run/entity"
	sessionentity "athena-golang/src/session/entity"
	skillentity "athena-golang/src/skill/entity"
	subagententity "athena-golang/src/subagent/entity"
	systempromptentity "athena-golang/src/systemprompt/entity"
	"gorm.io/gorm/schema"
)

// AllModels 返回全量 39 张数据库表对应的 GORM 模型实例，用于 Schema 核对与测试验证。
func AllModels() []schema.Tabler {
	return []schema.Tabler{
		// org & auth (6)
		orgentity.Department{},
		orgentity.User{},
		authentity.AuthSession{},
		orgentity.UserDepartment{},
		orgentity.DeptAdminScope{},
		accessentity.ResourceVisibilityGrant{},
		// preference (2)
		preferenceentity.UserWorkProfile{},
		preferenceentity.UserMemory{},
		// system_prompt (2)
		systempromptentity.SystemPromptVersion{},
		systempromptentity.SystemPromptSetting{},
		// llm (4)
		llmentity.LLMModelProfileVersion{},
		llmentity.LLMDefaultModelProfile{},
		llmentity.LLMCompressionPolicyVersion{},
		llmentity.LLMCurrentCompressionPolicy{},
		// workspace (7)
		projectentity.Project{},
		knowledgeentity.ProjectKnowledgeBase{},
		sessionentity.Session{},
		sessionentity.SessionContextSummary{},
		messageentity.ConversationMessage{},
		messageentity.ExecutionMessage{},
		fileentity.SessionFile{},
		// mcp_tool (2)
		mcpentity.MCPServer{},
		mcpentity.MCPTool{},
		// skill_subagent (4)
		skillentity.Skill{},
		skillentity.SkillVersion{},
		skillentity.SkillExecution{},
		subagententity.Subagent{},
		// knowledge (7)
		knowledgeentity.KnowledgeBase{},
		knowledgeentity.KnowledgeSource{},
		knowledgeentity.KnowledgeDocument{},
		knowledgeentity.KnowledgeDocumentVersion{},
		knowledgeentity.KnowledgeChunk{},
		knowledgeentity.KnowledgeJob{},
		knowledgeentity.KnowledgeRequest{},
		// run (5)
		runentity.Run{},
		runentity.RunRequest{},
		runentity.RunEvent{},
		runentity.RunInputRequest{},
		runentity.RunToolCall{},
	}
}
