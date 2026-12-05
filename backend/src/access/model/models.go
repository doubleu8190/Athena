package model

import (
	"fmt"
	"time"

	secmodel "athena-golang/src/security/model"
)

// VisibilityScope 资产可见层级：公司全局、部门协作或个人私有。
type VisibilityScope string

const (
	VisibilityScopeCompany    VisibilityScope = "company"
	VisibilityScopeDepartment VisibilityScope = "department"
	VisibilityScopePersonal   VisibilityScope = "personal"
)

func (v VisibilityScope) Value() string { return string(v) }

func ParseVisibilityScope(raw string) (VisibilityScope, error) {
	switch VisibilityScope(raw) {
	case VisibilityScopeCompany, VisibilityScopeDepartment, VisibilityScopePersonal:
		return VisibilityScope(raw), nil
	default:
		return "", fmt.Errorf("visibility_scope_invalid: %s", raw)
	}
}

// ResourceType 接入统一三层可见性授权引擎的四类核心资产类型。
type ResourceType string

const (
	ResourceTypeKnowledgeBase ResourceType = "knowledge_base"
	ResourceTypeSkill         ResourceType = "skill"
	ResourceTypeMCPServer     ResourceType = "mcp_server"
	ResourceTypeSubagent      ResourceType = "subagent"
)

func (r ResourceType) Value() string { return string(r) }

func (r ResourceType) SupportsPersonalScope() bool {
	return r == ResourceTypeKnowledgeBase || r == ResourceTypeSkill
}

func (r ResourceType) IsDeptAdminManageable() bool {
	return r == ResourceTypeKnowledgeBase || r == ResourceTypeSkill
}

func ParseResourceType(raw string) (ResourceType, error) {
	switch ResourceType(raw) {
	case ResourceTypeKnowledgeBase, ResourceTypeSkill, ResourceTypeMCPServer, ResourceTypeSubagent:
		return ResourceType(raw), nil
	default:
		return "", fmt.Errorf("resource_type_invalid: %s", raw)
	}
}

// GrantTargetType resource_visibility_grants 支持的授权对象类型。
type GrantTargetType string

const (
	GrantTargetTypeDepartment GrantTargetType = "department"
	GrantTargetTypeRole       GrantTargetType = "role"
)

func (g GrantTargetType) Value() string { return string(g) }

func ParseGrantTargetType(raw string) (GrantTargetType, error) {
	switch GrantTargetType(raw) {
	case GrantTargetTypeDepartment, GrantTargetTypeRole:
		return GrantTargetType(raw), nil
	default:
		return "", fmt.Errorf("grant_target_type_invalid: %s", raw)
	}
}

// VisibilityGrantInput 创建或更新资源可见性授权时的单条输入。
type VisibilityGrantInput struct {
	TargetType            GrantTargetType `json:"target_type"`
	TargetID              string          `json:"target_id"`
	IncludeSubdepartments bool            `json:"include_subdepartments"`
}

// VisibilityGrant 已持久化的单条资源可见性授权记录。
type VisibilityGrant struct {
	ID                    string          `json:"id"`
	ResourceType          ResourceType    `json:"resource_type"`
	ResourceID            string          `json:"resource_id"`
	TargetType            GrantTargetType `json:"target_type"`
	TargetID              string          `json:"target_id"`
	IncludeSubdepartments bool            `json:"include_subdepartments"`
	CreatedAt             time.Time       `json:"created_at"`
}

// ResourceAccessTarget 权限判定所需的最小资源归属投影。
type ResourceAccessTarget struct {
	ResourceType      ResourceType
	ResourceID        string
	VisibilityScope   VisibilityScope
	OwnerID           string
	OwnerDepartmentID string
}

// UserAccessSnapshot 实时从数据库加载的用户角色、状态、部门祖先链及部门管理员管辖子树快照。
type UserAccessSnapshot struct {
	UserID                      string
	Role                        secmodel.UserRole
	IsActive                    bool
	DirectDepartmentIDs         map[string]bool
	AncestorDepartmentIDs       map[string]bool
	ManagedDepartmentIDs        map[string]bool
	SubtreeManagedDepartmentIDs map[string]bool
}

// ResolvedVisibilityConfig ResolveAndValidateVisibility 的校验结果；Grants 为 nil 表示更新操作保持原有授权不变。
type ResolvedVisibilityConfig struct {
	VisibilityScope   VisibilityScope
	OwnerDepartmentID string
	Grants            []VisibilityGrantInput
}
