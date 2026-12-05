package model

import (
	"time"

	authmodel "athena-golang/src/auth/model"
	secmodel "athena-golang/src/security/model"
)

type DepartmentResponse struct {
	ID         string     `json:"id"`
	ExternalID string     `json:"external_id"`
	ParentID   *string    `json:"parent_id"`
	Name       string     `json:"name"`
	Path       string     `json:"path"`
	OrderIndex int        `json:"order_index"`
	Status     string     `json:"status"`
	UserCount  int64      `json:"user_count"`
	SyncedAt   *time.Time `json:"synced_at"`
	CreatedAt  time.Time  `json:"created_at"`
	UpdatedAt  time.Time  `json:"updated_at"`
}

type DepartmentListResponse struct {
	Items []DepartmentResponse `json:"items"`
}

type DeptAdminScopeResponse struct {
	DepartmentID          string `json:"department_id"`
	DepartmentName        string `json:"department_name"`
	DepartmentPath        string `json:"department_path"`
	IncludeSubdepartments bool   `json:"include_subdepartments"`
}

type OrgUserResponse struct {
	ID                   string                         `json:"id"`
	Email                *string                        `json:"email"`
	DisplayName          *string                        `json:"display_name"`
	Role                 secmodel.UserRole              `json:"role"`
	Status               string                         `json:"status"`
	AuthProvider         string                         `json:"auth_provider"`
	EmployeeNo           *string                        `json:"employee_no"`
	JobTitle             *string                        `json:"job_title"`
	AvatarURL            *string                        `json:"avatar_url"`
	LastSyncedAt         *time.Time                     `json:"last_synced_at"`
	CreatedAt            time.Time                      `json:"created_at"`
	UpdatedAt            time.Time                      `json:"updated_at"`
	Departments          []authmodel.UserDepartmentItem `json:"departments"`
	ManagedDepartments   []DeptAdminScopeResponse       `json:"managed_departments"`
	ManagedDepartmentIDs []string                       `json:"managed_department_ids"`
}

type OrgUserListResponse struct {
	Items    []OrgUserResponse `json:"items"`
	Total    int64             `json:"total"`
	Page     int               `json:"page"`
	PageSize int               `json:"page_size"`
}

type ManagedDepartmentInput struct {
	DepartmentID          string `json:"department_id"`
	IncludeSubdepartments bool   `json:"include_subdepartments"`
}

type UpdateUserRoleRequest struct {
	Role               string                   `json:"role"`
	ManagedDepartments []ManagedDepartmentInput `json:"managed_departments"`
}

type UpdateUserStatusRequest struct {
	Status string `json:"status"`
}

type FeishuSyncResponse struct {
	DepartmentsUpserted int       `json:"departments_upserted"`
	DepartmentsArchived int       `json:"departments_archived"`
	UsersUpserted       int       `json:"users_upserted"`
	UsersDisabled       int       `json:"users_disabled"`
	SessionsRevoked     int       `json:"sessions_revoked"`
	SyncedAt            time.Time `json:"synced_at"`
}

type FeishuUserIdentity struct {
	UnionID    string
	OpenID     string
	Name       string
	Email      string
	AvatarURL  string
	EmployeeNo string
	JobTitle   string
}

type RemoteDepartment struct {
	ExternalID       string
	ParentExternalID string
	Name             string
	OrderIndex       int
	IsDeleted        bool
}

type RemoteEmployee struct {
	UnionID               string
	OpenID                string
	Name                  string
	Email                 string
	EmployeeNo            string
	AvatarURL             string
	JobTitle              string
	DepartmentExternalIDs []string
	IsActive              bool
}
