package entity

import "time"

// DepartmentEntity 企业通讯录部门实体（映射 departments 表）。
type DepartmentEntity struct {
	ID         string     `gorm:"column:id;primaryKey"`
	ExternalID string     `gorm:"column:external_id"`
	ParentID   *string    `gorm:"column:parent_id"`
	Name       string     `gorm:"column:name"`
	Path       string     `gorm:"column:path"`
	OrderIndex int        `gorm:"column:order_index"`
	Status     string     `gorm:"column:status"`
	SyncedAt   *time.Time `gorm:"column:synced_at"`
	CreatedAt  time.Time  `gorm:"column:created_at"`
	UpdatedAt  time.Time  `gorm:"column:updated_at"`
}

func (DepartmentEntity) TableName() string { return "departments" }

// DeptAdminScopeEntity 部门管理员管辖范围实体（映射 dept_admin_scopes 表）。
type DeptAdminScopeEntity struct {
	UserID                string    `gorm:"column:user_id;primaryKey"`
	DepartmentID          string    `gorm:"column:department_id;primaryKey"`
	IncludeSubdepartments bool      `gorm:"column:include_subdepartments"`
	GrantedBy             *string   `gorm:"column:granted_by"`
	CreatedAt             time.Time `gorm:"column:created_at"`
}

func (DeptAdminScopeEntity) TableName() string { return "dept_admin_scopes" }

// UserDepartmentEntity 用户与部门多对多归属关系实体（映射 user_departments 表）。
type UserDepartmentEntity struct {
	UserID       string `gorm:"column:user_id;primaryKey"`
	DepartmentID string `gorm:"column:department_id;primaryKey"`
	IsPrimary    bool   `gorm:"column:is_primary"`
}

func (UserDepartmentEntity) TableName() string { return "user_departments" }

// UserEntity 平台用户实体（映射 users 表）。
type UserEntity struct {
	ID              string     `gorm:"column:id;primaryKey"`
	Email           *string    `gorm:"column:email"`
	PasswordHash    *string    `gorm:"column:password_hash"`
	DisplayName     *string    `gorm:"column:display_name"`
	Status          string     `gorm:"column:status"`
	Role            string     `gorm:"column:role"`
	AuthProvider    string     `gorm:"column:auth_provider"`
	ExternalUnionID *string    `gorm:"column:external_union_id"`
	ExternalOpenID  *string    `gorm:"column:external_open_id"`
	EmployeeNo      *string    `gorm:"column:employee_no"`
	AvatarURL       *string    `gorm:"column:avatar_url"`
	JobTitle        *string    `gorm:"column:job_title"`
	LastSyncedAt    *time.Time `gorm:"column:last_synced_at"`
	CreatedAt       time.Time  `gorm:"column:created_at"`
	UpdatedAt       time.Time  `gorm:"column:updated_at"`
	DeletedTime     *time.Time `gorm:"column:deleted_time"`
}

func (UserEntity) TableName() string { return "users" }
