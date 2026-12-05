package model

import (
	"time"

	"athena-golang/src/common"
	secmodel "athena-golang/src/security/model"
)

type AuthProvidersResponse struct {
	FeishuEnabled     bool `json:"feishu_enabled"`
	LocalLoginEnabled bool `json:"local_login_enabled"`
	MockEnabled       bool `json:"mock_enabled"`
}

type LoginRequest struct {
	Email      string `json:"email"`
	Password   string `json:"password"`
	RememberMe bool   `json:"remember_me"`
}

type ChangePasswordRequest struct {
	CurrentPassword string `json:"current_password"`
	NewPassword     string `json:"new_password"`
}

type UpdateCurrentUserRequest struct {
	DisplayName *string `json:"display_name"`
}

type MockLoginRequest struct {
	UserID string `json:"user_id"`
}

type UserDepartmentItem struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	Path      string `json:"path"`
	IsPrimary bool   `json:"is_primary"`
}

type UserOrgMembership struct {
	Departments          []UserDepartmentItem
	ManagedDepartmentIDs []string
}

type UserResponse struct {
	ID                   string               `json:"id"`
	Email                *string              `json:"email"`
	DisplayName          *string              `json:"display_name"`
	CreatedAt            time.Time            `json:"created_at"`
	Role                 secmodel.UserRole    `json:"role"`
	AuthProvider         string               `json:"auth_provider"`
	EmployeeNo           *string              `json:"employee_no"`
	JobTitle             *string              `json:"job_title"`
	AvatarURL            *string              `json:"avatar_url"`
	Departments          []UserDepartmentItem `json:"departments"`
	ManagedDepartmentIDs []string             `json:"managed_department_ids"`
}

type MockUserResponse struct {
	ID                   string               `json:"id"`
	DisplayName          *string              `json:"display_name"`
	Email                *string              `json:"email"`
	Role                 secmodel.UserRole    `json:"role"`
	EmployeeNo           *string              `json:"employee_no"`
	JobTitle             *string              `json:"job_title"`
	AvatarURL            *string              `json:"avatar_url"`
	Departments          []UserDepartmentItem `json:"departments"`
	ManagedDepartmentIDs []string             `json:"managed_department_ids"`
}

type MockUserListResponse struct {
	Items []MockUserResponse `json:"items"`
}

type IssuedAuthResult struct {
	User          secmodel.AuthUser
	Token         string
	ExpiresAt     time.Time
	MaxAgeSeconds int
}

// SHA256Hex 对高熵原始 Session Token 计算 SHA-256 小写十六进制摘要。
func SHA256Hex(token string) string {
	return common.SHA256HexString(token)
}
