package model

import (
	"fmt"
	"time"
)

// UserRole 企业分权角色枚举：超级管理员、部门管理员与普通成员。
type UserRole string

const (
	UserRoleSuperAdmin UserRole = "super_admin"
	UserRoleDeptAdmin  UserRole = "dept_admin"
	UserRoleMember     UserRole = "member"
)

func (r UserRole) Value() string {
	return string(r)
}

func ParseUserRole(raw string) (UserRole, error) {
	switch UserRole(raw) {
	case UserRoleSuperAdmin, UserRoleDeptAdmin, UserRoleMember:
		return UserRole(raw), nil
	default:
		return "", fmt.Errorf("user_role_invalid: %s", raw)
	}
}

// AuthUser 已认证用户视图（供安全过滤器和业务服务消费）。
type AuthUser struct {
	ID           string    `json:"id"`
	Email        string    `json:"email"`
	DisplayName  string    `json:"display_name"`
	Status       string    `json:"status"`
	Role         UserRole  `json:"role"`
	AuthProvider string    `json:"auth_provider"`
	AvatarURL    *string   `json:"avatar_url"`
	JobTitle     *string   `json:"job_title"`
	CreatedAt    time.Time `json:"created_at"`
	UpdatedAt    time.Time `json:"updated_at"`
}

// AuthContext 一次已通过服务端验证的登录上下文。
type AuthContext struct {
	User      AuthUser `json:"user"`
	SessionID string   `json:"session_id"`
}

// Authenticator HTTP 鉴权层所需的会话 Token 验证端口（由 AuthService 实现）。
type Authenticator interface {
	Authenticate(token string) (*AuthContext, error)
}
