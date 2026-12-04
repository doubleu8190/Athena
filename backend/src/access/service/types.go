package access

import "time"

// ResourceType 统一四条业务线受控资源类型。
type ResourceType string

const (
	ResourceKnowledgeBase ResourceType = "knowledge_base"
	ResourceSkill         ResourceType = "skill"
	ResourceMCPServer     ResourceType = "mcp_server"
	ResourceSubagent      ResourceType = "subagent"
)

// VisibilityScope 统一三层可见范围。
type VisibilityScope string

const (
	VisibilityCompany    VisibilityScope = "company"
	VisibilityDepartment VisibilityScope = "department"
	VisibilityPersonal   VisibilityScope = "personal"
)

// GrantTargetType 精准授权目标类型。
type GrantTargetType string

const (
	GrantTargetDepartment GrantTargetType = "department"
	GrantTargetRole       GrantTargetType = "role"
)

// IsPersonalCapable 判断资源类型是否支持 personal 层级。
func IsPersonalCapable(rt ResourceType) bool {
	return rt == ResourceKnowledgeBase || rt == ResourceSkill
}

// IsDeptAdminManageable 判断资源类型是否允许部门管理员在管辖部门下管理。
func IsDeptAdminManageable(rt ResourceType) bool {
	return rt == ResourceKnowledgeBase || rt == ResourceSkill
}

// UserAccessSnapshot 用户实时权限快照。
type UserAccessSnapshot struct {
	UserID                string
	Role                  string
	IsActive              bool
	DirectDepartmentIDs   map[string]struct{}
	AncestorDepartmentIDs map[string]struct{}
	ManagedDepartmentIDs  map[string]struct{}
}

// ResourceAccessTarget 受控资源归属元数据。
type ResourceAccessTarget struct {
	ResourceType      ResourceType
	ResourceID        string
	VisibilityScope   VisibilityScope
	OwnerID           *string
	OwnerDepartmentID *string
}

// VisibilityGrant 资源可见性授权记录。
type VisibilityGrant struct {
	ID                    string
	ResourceType          ResourceType
	ResourceID            string
	TargetType            GrantTargetType
	TargetID              string
	IncludeSubdepartments bool
	CreatedAt             time.Time
}

// VisibilityGrantInput 创建或更新资源时提交的授权目标。
type VisibilityGrantInput struct {
	TargetType            GrantTargetType `json:"target_type"`
	TargetID              string          `json:"target_id"`
	IncludeSubdepartments bool            `json:"include_subdepartments"`
}
