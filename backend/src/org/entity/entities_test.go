package entity

import "testing"

func TestOrgEntityTableNames(t *testing.T) {
	if (DepartmentEntity{}).TableName() != "departments" {
		t.Fatalf("DepartmentEntity TableName")
	}
	if (DeptAdminScopeEntity{}).TableName() != "dept_admin_scopes" {
		t.Fatalf("DeptAdminScopeEntity TableName")
	}
	if (UserDepartmentEntity{}).TableName() != "user_departments" {
		t.Fatalf("UserDepartmentEntity TableName")
	}
	if (UserEntity{}).TableName() != "users" {
		t.Fatalf("UserEntity TableName")
	}
}
