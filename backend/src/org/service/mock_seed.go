package org

import (
	orgentity "athena-golang/src/org/entity"
	"context"
	"time"

	"athena-golang/src/common"
	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

const (
	MockDeptRootID     = "dept_mock_root"
	MockDeptRDID       = "dept_mock_rd"
	MockDeptPlatformID = "dept_mock_platform"
	MockDeptFinID      = "dept_mock_fin"
	MockDeptHRID       = "dept_mock_hr"
)

// MockDepartmentSeed 非生产 Mock 部门种子定义。
type MockDepartmentSeed struct {
	ID         string
	ExternalID string
	ParentID   *string
	Name       string
	Path       string
	OrderIndex int
}

// MockUserSpec 非生产 Mock 测试账号定义。
type MockUserSpec struct {
	ID          string
	DisplayName string
	Email       string
	Role        string
	EmployeeNo  string
	JobTitle    string
	DeptID      string
}

// MockDeptAdminScopeSeed 非生产 Mock 部门管理员范围种子定义。
type MockDeptAdminScopeSeed struct {
	UserID                string
	DepartmentID          string
	IncludeSubdepartments bool
}

func strPtr(s string) *string { return &s }

// MockDepartments 返回与 Athena_v2 完全一致的 5 个 Mock 部门。
func MockDepartments() []MockDepartmentSeed {
	return []MockDepartmentSeed{
		{
			ID:         MockDeptRootID,
			ExternalID: "mock_dept_root",
			ParentID:   nil,
			Name:       "集团总部",
			Path:       "/" + MockDeptRootID + "/",
			OrderIndex: 1,
		},
		{
			ID:         MockDeptRDID,
			ExternalID: "mock_dept_rd",
			ParentID:   strPtr(MockDeptRootID),
			Name:       "研发部",
			Path:       "/" + MockDeptRootID + "/" + MockDeptRDID + "/",
			OrderIndex: 10,
		},
		{
			ID:         MockDeptPlatformID,
			ExternalID: "mock_dept_platform",
			ParentID:   strPtr(MockDeptRDID),
			Name:       "平台架构组",
			Path:       "/" + MockDeptRootID + "/" + MockDeptRDID + "/" + MockDeptPlatformID + "/",
			OrderIndex: 11,
		},
		{
			ID:         MockDeptFinID,
			ExternalID: "mock_dept_fin",
			ParentID:   strPtr(MockDeptRootID),
			Name:       "财务部",
			Path:       "/" + MockDeptRootID + "/" + MockDeptFinID + "/",
			OrderIndex: 20,
		},
		{
			ID:         MockDeptHRID,
			ExternalID: "mock_dept_hr",
			ParentID:   strPtr(MockDeptRootID),
			Name:       "人力资源部",
			Path:       "/" + MockDeptRootID + "/" + MockDeptHRID + "/",
			OrderIndex: 30,
		},
	}
}

// MockUserSpecs 返回与 Athena_v2 完全一致的 6 个 Mock 多角色测试账号。
func MockUserSpecs() []MockUserSpec {
	return []MockUserSpec{
		{"mock_super_admin", "系统超管", "mock_super_admin@mock.athena.local", "super_admin", "MOCK001", "系统超级管理员", MockDeptRootID},
		{"mock_fin_admin", "财务主管", "mock_fin_admin@mock.athena.local", "dept_admin", "MOCK002", "财务部负责人", MockDeptFinID},
		{"mock_rd_admin", "研发主管", "mock_rd_admin@mock.athena.local", "dept_admin", "MOCK003", "研发部负责人", MockDeptRDID},
		{"mock_fin_member", "财务员工", "mock_fin_member@mock.athena.local", "member", "MOCK004", "高级财务专员", MockDeptFinID},
		{"mock_rd_member", "研发员工", "mock_rd_member@mock.athena.local", "member", "MOCK005", "平台架构师", MockDeptPlatformID},
		{"mock_hr_member", "人事员工", "mock_hr_member@mock.athena.local", "member", "MOCK006", "人力资源专员", MockDeptHRID},
	}
}

// MockAdminScopes 返回与 Athena_v2 完全一致的部门管理员范围种子。
func MockAdminScopes() []MockDeptAdminScopeSeed {
	return []MockDeptAdminScopeSeed{
		{UserID: "mock_fin_admin", DepartmentID: MockDeptFinID, IncludeSubdepartments: true},
		{UserID: "mock_rd_admin", DepartmentID: MockDeptRDID, IncludeSubdepartments: true},
	}
}

// SeedMockOrganization 幂等写入非生产本地 Mock 组织树与 6 个典型角色测试账号。
func SeedMockOrganization(ctx context.Context, db *gorm.DB) error {
	now := common.NowUTC()
	return db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		for _, d := range MockDepartments() {
			row := orgentity.Department{
				ID:         d.ID,
				ExternalID: d.ExternalID,
				ParentID:   d.ParentID,
				Name:       d.Name,
				Path:       d.Path,
				OrderIndex: d.OrderIndex,
				Status:     "active",
				SyncedAt:   &now,
				CreatedAt:  now,
				UpdatedAt:  now,
			}
			if err := tx.Clauses(clause.OnConflict{
				Columns:   []clause.Column{{Name: "id"}},
				DoUpdates: clause.AssignmentColumns([]string{"external_id", "parent_id", "name", "path", "order_index", "status", "synced_at", "updated_at"}),
			}).Create(&row).Error; err != nil {
				return err
			}
		}

		for _, u := range MockUserSpecs() {
			dn := u.DisplayName
			email := u.Email
			empNo := u.EmployeeNo
			job := u.JobTitle
			row := orgentity.User{
				ID:           u.ID,
				Email:        &email,
				DisplayName:  &dn,
				Status:       "active",
				Role:         u.Role,
				AuthProvider: "mock",
				EmployeeNo:   &empNo,
				JobTitle:     &job,
				LastSyncedAt: &now,
				CreatedAt:    now,
				UpdatedAt:    now,
			}
			if err := tx.Clauses(clause.OnConflict{
				Columns:   []clause.Column{{Name: "id"}},
				DoUpdates: clause.AssignmentColumns([]string{"email", "display_name", "status", "role", "auth_provider", "employee_no", "job_title", "last_synced_at", "updated_at", "deleted_time"}),
			}).Create(&row).Error; err != nil {
				return err
			}

			binding := orgentity.UserDepartment{
				UserID:       u.ID,
				DepartmentID: u.DeptID,
				IsPrimary:    true,
			}
			if err := tx.Where("user_id = ?", u.ID).Delete(&orgentity.UserDepartment{}).Error; err != nil {
				return err
			}
			if err := tx.Create(&binding).Error; err != nil {
				return err
			}
		}

		for _, sc := range MockAdminScopes() {
			if err := tx.Where("user_id = ?", sc.UserID).Delete(&orgentity.DeptAdminScope{}).Error; err != nil {
				return err
			}
			row := orgentity.DeptAdminScope{
				UserID:                sc.UserID,
				DepartmentID:          sc.DepartmentID,
				IncludeSubdepartments: sc.IncludeSubdepartments,
				CreatedAt:             time.Time(now),
			}
			if err := tx.Create(&row).Error; err != nil {
				return err
			}
		}
		return nil
	})
}
