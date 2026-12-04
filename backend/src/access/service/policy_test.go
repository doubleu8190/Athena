package access

import "testing"

func strPtr(s string) *string { return &s }

func TestParseDepartmentPathIDs(t *testing.T) {
	got := ParseDepartmentPathIDs("/dept_root/dept_rd/dept_platform/")
	if len(got) != 3 || got[0] != "dept_root" || got[1] != "dept_rd" || got[2] != "dept_platform" {
		t.Fatalf("unexpected path ids: %v", got)
	}
}

func TestEvaluateCanReadMatrix(t *testing.T) {
	superAdmin := &UserAccessSnapshot{UserID: "u_super", Role: "super_admin", IsActive: true}
	deptAdmin := &UserAccessSnapshot{
		UserID:                "u_rd_admin",
		Role:                  "dept_admin",
		IsActive:              true,
		DirectDepartmentIDs:   map[string]struct{}{"dept_rd": {}},
		AncestorDepartmentIDs: map[string]struct{}{"dept_root": {}, "dept_rd": {}},
		ManagedDepartmentIDs:  map[string]struct{}{"dept_rd": {}, "dept_platform": {}},
	}
	rdMember := &UserAccessSnapshot{
		UserID:                "u_rd_member",
		Role:                  "member",
		IsActive:              true,
		DirectDepartmentIDs:   map[string]struct{}{"dept_platform": {}},
		AncestorDepartmentIDs: map[string]struct{}{"dept_root": {}, "dept_rd": {}, "dept_platform": {}},
	}
	finMember := &UserAccessSnapshot{
		UserID:                "u_fin_member",
		Role:                  "member",
		IsActive:              true,
		DirectDepartmentIDs:   map[string]struct{}{"dept_fin": {}},
		AncestorDepartmentIDs: map[string]struct{}{"dept_root": {}, "dept_fin": {}},
	}
	disabledUser := &UserAccessSnapshot{UserID: "u_off", Role: "super_admin", IsActive: false}

	// 1. personal 仅 owner 本人可读，超管也不可越权
	personalTarget := ResourceAccessTarget{
		ResourceType:    ResourceKnowledgeBase,
		ResourceID:      "kb_1",
		VisibilityScope: VisibilityPersonal,
		OwnerID:         strPtr("u_rd_member"),
	}
	if !EvaluateCanRead(rdMember, personalTarget, nil, nil) {
		t.Fatal("owner should read personal resource")
	}
	if EvaluateCanRead(superAdmin, personalTarget, nil, nil) {
		t.Fatal("super_admin must not read others personal resource")
	}

	// 2. company 全体活跃用户可读，停用用户拒绝
	companyTarget := ResourceAccessTarget{ResourceType: ResourceSkill, ResourceID: "sk_1", VisibilityScope: VisibilityCompany}
	if !EvaluateCanRead(finMember, companyTarget, nil, nil) {
		t.Fatal("active member should read company resource")
	}
	if EvaluateCanRead(disabledUser, companyTarget, nil, nil) {
		t.Fatal("disabled user must be denied")
	}

	// 3. department 授权与归档部门失效边界
	deptTarget := ResourceAccessTarget{
		ResourceType:      ResourceKnowledgeBase,
		ResourceID:        "kb_rd",
		VisibilityScope:   VisibilityDepartment,
		OwnerDepartmentID: strPtr("dept_rd"),
	}
	grants := []VisibilityGrant{
		{TargetType: GrantTargetDepartment, TargetID: "dept_rd", IncludeSubdepartments: true},
	}
	activeDepts := map[string]struct{}{"dept_rd": {}}

	if !EvaluateCanRead(deptAdmin, deptTarget, nil, nil) {
		t.Fatal("dept_admin should read managed department resource")
	}
	if !EvaluateCanRead(rdMember, deptTarget, grants, activeDepts) {
		t.Fatal("subdepartment member should read via include_subdepartments grant")
	}
	if EvaluateCanRead(finMember, deptTarget, grants, activeDepts) {
		t.Fatal("unrelated department member must be denied")
	}
	// 目标授权部门归档后失效
	if EvaluateCanRead(rdMember, deptTarget, grants, map[string]struct{}{}) {
		t.Fatal("archived grant department must invalidate grant")
	}
}

func TestEvaluateCanManageMatrix(t *testing.T) {
	superAdmin := &UserAccessSnapshot{UserID: "u_super", Role: "super_admin", IsActive: true}
	deptAdmin := &UserAccessSnapshot{
		UserID:               "u_rd_admin",
		Role:                 "dept_admin",
		IsActive:             true,
		ManagedDepartmentIDs: map[string]struct{}{"dept_rd": {}},
	}
	member := &UserAccessSnapshot{UserID: "u_mem", Role: "member", IsActive: true}

	if !EvaluateCanManage(superAdmin, ResourceMCPServer, VisibilityCompany, nil, nil) {
		t.Fatal("super_admin should manage company mcp_server")
	}
	if EvaluateCanManage(deptAdmin, ResourceMCPServer, VisibilityDepartment, nil, strPtr("dept_rd")) {
		t.Fatal("dept_admin must not manage mcp_server")
	}
	if !EvaluateCanManage(deptAdmin, ResourceSkill, VisibilityDepartment, nil, strPtr("dept_rd")) {
		t.Fatal("dept_admin should manage skill in managed department")
	}
	if EvaluateCanManage(deptAdmin, ResourceSkill, VisibilityDepartment, nil, strPtr("dept_fin")) {
		t.Fatal("dept_admin must not manage skill in unmanaged department")
	}
	if !EvaluateCanManage(member, ResourceKnowledgeBase, VisibilityPersonal, strPtr("u_mem"), nil) {
		t.Fatal("member should manage own personal knowledge_base")
	}
	if EvaluateCanManage(member, ResourceMCPServer, VisibilityPersonal, strPtr("u_mem"), nil) {
		t.Fatal("mcp_server cannot be personal")
	}
}
