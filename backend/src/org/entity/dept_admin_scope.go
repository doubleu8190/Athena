package entity

import (
	"time"
)

// DeptAdminScope 对应 dept_admin_scopes 表。
type DeptAdminScope struct {
	UserID                string    `gorm:"column:user_id;primaryKey;type:varchar(128)"`
	DepartmentID          string    `gorm:"column:department_id;primaryKey;type:varchar(64)"`
	IncludeSubdepartments bool      `gorm:"column:include_subdepartments;not null;default:true"`
	GrantedBy             *string   `gorm:"column:granted_by;type:varchar(128)"`
	CreatedAt             time.Time `gorm:"column:created_at;type:timestamptz;not null"`
}

func (DeptAdminScope) TableName() string { return "dept_admin_scopes" }
