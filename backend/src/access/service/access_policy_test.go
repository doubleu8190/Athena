package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"strings"
	"sync"
	"testing"
	"time"

	accrepository "athena-golang/src/access/repository"
	accmodel "athena-golang/src/access/model"
	orgrepository "athena-golang/src/org/repository"
	secmodel "athena-golang/src/security/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type accSQLResult struct{ n int64 }

func (r accSQLResult) LastInsertId() (int64, error) { return 0, nil }
func (r accSQLResult) RowsAffected() (int64, error) { return r.n, nil }

type accSQLRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *accSQLRows) Columns() []string { return r.cols }
func (r *accSQLRows) Close() error      { return nil }
func (r *accSQLRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type accSQLHandler struct {
	queryFn func(query string, args []driver.NamedValue) (driver.Rows, error)
	execFn  func(query string, args []driver.NamedValue) (driver.Result, error)
}

var (
	accDriverOnce sync.Once
	accHandlersMu sync.Mutex
	accHandlers   = map[string]*accSQLHandler{}
)

type accSQLDriver struct{}

func (d *accSQLDriver) Open(dsn string) (driver.Conn, error) {
	accHandlersMu.Lock()
	h := accHandlers[dsn]
	accHandlersMu.Unlock()
	return &accSQLConn{h: h}, nil
}

type accSQLConn struct{ h *accSQLHandler }

func (c *accSQLConn) Prepare(query string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *accSQLConn) Close() error                              { return nil }
func (c *accSQLConn) Begin() (driver.Tx, error)                 { return &accSQLTx{}, nil }
func (c *accSQLConn) BeginTx(ctx context.Context, opts driver.TxOptions) (driver.Tx, error) {
	return &accSQLTx{}, nil
}
func (c *accSQLConn) ExecContext(ctx context.Context, query string, args []driver.NamedValue) (driver.Result, error) {
	if c.h != nil && c.h.execFn != nil {
		return c.h.execFn(query, args)
	}
	return accSQLResult{n: 1}, nil
}
func (c *accSQLConn) QueryContext(ctx context.Context, query string, args []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(query, args)
	}
	return &accSQLRows{}, nil
}

type accSQLTx struct{}

func (t *accSQLTx) Commit() error   { return nil }
func (t *accSQLTx) Rollback() error { return nil }

func newTestAccessService(t *testing.T, h *accSQLHandler) (*AccessPolicyService, *gorm.DB) {
	t.Helper()
	accDriverOnce.Do(func() {
		sql.Register("access_svc_mock_pg", &accSQLDriver{})
	})
	dsn := t.Name()
	accHandlersMu.Lock()
	accHandlers[dsn] = h
	accHandlersMu.Unlock()
	t.Cleanup(func() {
		accHandlersMu.Lock()
		delete(accHandlers, dsn)
		accHandlersMu.Unlock()
	})
	sqlDB, err := sql.Open("access_svc_mock_pg", dsn)
	if err != nil {
		t.Fatalf("sql.Open: %v", err)
	}
	t.Cleanup(func() { _ = sqlDB.Close() })
	db, err := gorm.Open(postgres.New(postgres.Config{
		Conn:                 sqlDB,
		PreferSimpleProtocol: true,
	}), &gorm.Config{
		Logger:                 logger.Discard,
		SkipDefaultTransaction: true,
	})
	if err != nil {
		t.Fatalf("gorm.Open: %v", err)
	}
	svc := NewAccessPolicyService(
		db,
		orgrepository.NewUserRepository(db),
		orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db),
		orgrepository.NewDeptAdminScopeRepository(db),
		accrepository.NewResourceVisibilityGrantRepository(db),
	)
	return svc, db
}

func TestAccessPolicyEvaluator(t *testing.T) {
	if got := ParseDepartmentPathIDs(""); got != nil {
		t.Fatalf("expected nil for empty path")
	}
	ids := ParseDepartmentPathIDs("/d1/d2/d1/d3/")
	if len(ids) != 3 || ids[0] != "d1" || ids[1] != "d2" || ids[2] != "d3" {
		t.Fatalf("unexpected ParseDepartmentPathIDs: %v", ids)
	}

	// EvaluateCanRead
	if EvaluateCanRead(nil, &accmodel.ResourceAccessTarget{}, nil, nil) {
		t.Fatalf("nil snapshot must be false")
	}
	inactive := &accmodel.UserAccessSnapshot{UserID: "u1", IsActive: false}
	if EvaluateCanRead(inactive, &accmodel.ResourceAccessTarget{}, nil, nil) {
		t.Fatalf("inactive snapshot must be false")
	}
	member := &accmodel.UserAccessSnapshot{
		UserID:                "u1",
		Role:                  secmodel.UserRoleMember,
		IsActive:              true,
		DirectDepartmentIDs:   map[string]bool{"d2": true},
		AncestorDepartmentIDs: map[string]bool{"d1": true, "d2": true},
	}
	if !EvaluateCanRead(member, &accmodel.ResourceAccessTarget{VisibilityScope: accmodel.VisibilityScopePersonal, OwnerID: "u1"}, nil, nil) {
		t.Fatalf("owner should read personal")
	}
	if EvaluateCanRead(member, &accmodel.ResourceAccessTarget{VisibilityScope: accmodel.VisibilityScopePersonal, OwnerID: "u2"}, nil, nil) {
		t.Fatalf("non-owner should not read personal")
	}
	if !EvaluateCanRead(member, &accmodel.ResourceAccessTarget{VisibilityScope: accmodel.VisibilityScopeCompany}, nil, nil) {
		t.Fatalf("active user should read company")
	}
	super := &accmodel.UserAccessSnapshot{UserID: "sa", Role: secmodel.UserRoleSuperAdmin, IsActive: true}
	if !EvaluateCanRead(super, &accmodel.ResourceAccessTarget{VisibilityScope: accmodel.VisibilityScopeDepartment}, nil, nil) {
		t.Fatalf("super_admin should read dept")
	}
	deptAdmin := &accmodel.UserAccessSnapshot{
		UserID:               "da",
		Role:                 secmodel.UserRoleDeptAdmin,
		IsActive:             true,
		ManagedDepartmentIDs: map[string]bool{"d1": true},
	}
	if !EvaluateCanRead(deptAdmin, &accmodel.ResourceAccessTarget{VisibilityScope: accmodel.VisibilityScopeDepartment, OwnerDepartmentID: "d1"}, nil, nil) {
		t.Fatalf("dept_admin should read own managed dept")
	}
	deptTarget := &accmodel.ResourceAccessTarget{VisibilityScope: accmodel.VisibilityScopeDepartment, OwnerDepartmentID: "d9"}
	// Inactive grant dept ignored
	if EvaluateCanRead(member, deptTarget, []accmodel.VisibilityGrant{{TargetType: accmodel.GrantTargetTypeDepartment, TargetID: "d2"}}, map[string]bool{}) {
		t.Fatalf("inactive grant dept should not grant access")
	}
	// Direct dept match
	if !EvaluateCanRead(member, deptTarget, []accmodel.VisibilityGrant{{TargetType: accmodel.GrantTargetTypeDepartment, TargetID: "d2", IncludeSubdepartments: false}}, map[string]bool{"d2": true}) {
		t.Fatalf("direct dept grant should allow")
	}
	// Subdept ancestor match
	if !EvaluateCanRead(member, deptTarget, []accmodel.VisibilityGrant{{TargetType: accmodel.GrantTargetTypeDepartment, TargetID: "d1", IncludeSubdepartments: true}}, map[string]bool{"d1": true}) {
		t.Fatalf("ancestor dept grant with subdepts should allow")
	}
	// Role match
	if !EvaluateCanRead(member, deptTarget, []accmodel.VisibilityGrant{{TargetType: accmodel.GrantTargetTypeRole, TargetID: "member"}}, nil) {
		t.Fatalf("role grant should allow")
	}
	// No match
	if EvaluateCanRead(member, deptTarget, []accmodel.VisibilityGrant{{TargetType: accmodel.GrantTargetTypeRole, TargetID: "super_admin"}}, nil) {
		t.Fatalf("non-matching role grant should deny")
	}

	// EvaluateCanManage
	if EvaluateCanManage(nil, accmodel.ResourceTypeSkill, accmodel.VisibilityScopePersonal, "u1", "") {
		t.Fatalf("nil snapshot cannot manage")
	}
	if EvaluateCanManage(member, accmodel.ResourceTypeMCPServer, accmodel.VisibilityScopePersonal, "u1", "") {
		t.Fatalf("mcp_server does not support personal")
	}
	if !EvaluateCanManage(member, accmodel.ResourceTypeSkill, accmodel.VisibilityScopePersonal, "u1", "") {
		t.Fatalf("owner can manage personal skill")
	}
	if !EvaluateCanManage(super, accmodel.ResourceTypeSkill, accmodel.VisibilityScopeCompany, "u1", "") {
		t.Fatalf("super_admin can manage company")
	}
	if EvaluateCanManage(deptAdmin, accmodel.ResourceTypeSkill, accmodel.VisibilityScopeCompany, "da", "") {
		t.Fatalf("dept_admin cannot manage company")
	}
	if !EvaluateCanManage(super, accmodel.ResourceTypeSkill, accmodel.VisibilityScopeDepartment, "u1", "d9") {
		t.Fatalf("super_admin can manage any dept")
	}
	if !EvaluateCanManage(deptAdmin, accmodel.ResourceTypeSkill, accmodel.VisibilityScopeDepartment, "da", "d1") {
		t.Fatalf("dept_admin can manage managed dept skill")
	}
	if EvaluateCanManage(member, accmodel.ResourceTypeSkill, accmodel.VisibilityScopeDepartment, "u1", "d1") {
		t.Fatalf("member cannot manage dept skill")
	}
	if EvaluateCanManage(super, accmodel.ResourceTypeSkill, accmodel.VisibilityScope("unknown"), "sa", "") {
		t.Fatalf("unknown scope cannot be managed")
	}
}

func TestAccessPolicyServiceFullFlow(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	userRole := "dept_admin"
	userStatus := "active"
	var grantRows [][]driver.Value

	svc, db := newTestAccessService(t, &accSQLHandler{
		queryFn: func(query string, args []driver.NamedValue) (driver.Rows, error) {
			q := strings.ToLower(query)
			switch {
			case strings.Contains(q, `from "users"`):
				return &accSQLRows{
					cols: []string{"id", "role", "status"},
					data: [][]driver.Value{{"u1", userRole, userStatus}},
				}, nil
			case strings.Contains(q, `from "user_departments"`):
				return &accSQLRows{
					cols: []string{"user_id", "department_id"},
					data: [][]driver.Value{{"u1", "d2"}},
				}, nil
			case strings.Contains(q, `from "dept_admin_scopes"`):
				return &accSQLRows{
					cols: []string{"user_id", "department_id", "include_subdepartments"},
					data: [][]driver.Value{{"u1", "d1", true}},
				}, nil
			case strings.Contains(q, `from "departments"`):
				if strings.Contains(q, " in ") {
					// Return matching active departments
					return &accSQLRows{
						cols: []string{"id", "path", "status"},
						data: [][]driver.Value{
							{"d1", "/d1/", "active"},
							{"d2", "/d1/d2/", "active"},
						},
					}, nil
				}
				return &accSQLRows{
					cols: []string{"id", "path", "status"},
					data: [][]driver.Value{
						{"d1", "/d1/", "active"},
						{"d2", "/d1/d2/", "active"},
						{"d3", "/d3/", "active"},
					},
				}, nil
			case strings.Contains(q, `from "resource_visibility_grants"`):
				return &accSQLRows{
					cols: []string{"id", "resource_type", "resource_id", "target_type", "target_id", "include_subdepartments", "created_at"},
					data: grantRows,
				}, nil
			}
			return &accSQLRows{}, nil
		},
	})

	// Empty userID -> nil
	if snap, err := svc.GetUserSnapshot("  "); err != nil || snap != nil {
		t.Fatalf("expected nil snapshot for empty userID")
	}

	// Active dept_admin with subtree scope
	snap, err := svc.GetUserSnapshot("u1")
	if err != nil || snap == nil || !snap.IsActive || !snap.DirectDepartmentIDs["d2"] || !snap.AncestorDepartmentIDs["d1"] || !snap.ManagedDepartmentIDs["d2"] {
		t.Fatalf("unexpected snapshot: %+v err=%v", snap, err)
	}

	// CanReadTarget, FilterReadableTargets, CanCreateResource, CanManageResource
	grantRows = [][]driver.Value{
		{"g1", "skill", "s1", "department", "d1", true, now},
	}
	target := &accmodel.ResourceAccessTarget{
		ResourceType:      accmodel.ResourceTypeSkill,
		ResourceID:        "s1",
		VisibilityScope:   accmodel.VisibilityScopeDepartment,
		OwnerID:           "other",
		OwnerDepartmentID: "d2",
	}
	if ok, err := svc.CanReadTarget("u1", target); err != nil || !ok {
		t.Fatalf("CanReadTarget failed: %v %v", ok, err)
	}
	if err := svc.RequireReadableOrNotFound("u1", target, "skill_not_found"); err != nil {
		t.Fatalf("RequireReadableOrNotFound failed: %v", err)
	}
	if err := svc.RequireReadableOrNotFound("u1", nil, "skill_not_found"); err == nil {
		t.Fatalf("expected not found for nil target")
	}
	if err := svc.RequireManageable("u1", target, "skill_not_found"); err != nil {
		t.Fatalf("RequireManageable failed: %v", err)
	}
	if ok, err := svc.CanCreateResource("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopeDepartment, "d2"); err != nil || !ok {
		t.Fatalf("CanCreateResource failed: %v %v", ok, err)
	}
	if ok, err := svc.CanManageResource("u1", target); err != nil || !ok {
		t.Fatalf("CanManageResource failed: %v %v", ok, err)
	}
	if ok, err := svc.CanManageResource("u1", nil); err != nil || ok {
		t.Fatalf("CanManageResource nil should be false")
	}

	readable, err := svc.FilterReadableTargets("u1", accmodel.ResourceTypeSkill, []accmodel.ResourceAccessTarget{
		*target,
		{ResourceType: accmodel.ResourceTypeSkill, ResourceID: "s2", VisibilityScope: accmodel.VisibilityScopeCompany},
	})
	if err != nil || len(readable) != 2 {
		t.Fatalf("FilterReadableTargets unexpected: %+v %v", readable, err)
	}
	if rEmpty, err := svc.FilterReadableTargets("u1", accmodel.ResourceTypeSkill, nil); err != nil || rEmpty != nil {
		t.Fatalf("FilterReadableTargets empty unexpected")
	}

	// ResolveAndValidateVisibility error branches & success branches
	if _, err := svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeMCPServer, accmodel.VisibilityScopePersonal, "", nil, false, true, nil, false); err == nil {
		t.Fatalf("expected visibility_scope_unsupported")
	}
	if _, err := svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopeDepartment, "", nil, false, true, nil, false); err == nil {
		t.Fatalf("expected owner_department_required")
	}
	if _, err := svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopePersonal, "d1", nil, false, true, nil, false); err == nil {
		t.Fatalf("expected owner_department_not_allowed")
	}
	if _, err := svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopePersonal, "", []accmodel.VisibilityGrantInput{{TargetType: accmodel.GrantTargetTypeRole, TargetID: "member"}}, true, true, nil, false); err == nil {
		t.Fatalf("expected visibility_grants_not_allowed")
	}
	// Personal create success
	cfg, err := svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopePersonal, "", nil, false, true, nil, false)
	if err != nil || cfg.VisibilityScope != accmodel.VisibilityScopePersonal {
		t.Fatalf("personal resolve failed: %+v %v", cfg, err)
	}
	// Department default grants
	cfg, err = svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopeDepartment, "d1", nil, false, true, nil, false)
	if err != nil || len(cfg.Grants) != 1 || !cfg.Grants[0].IncludeSubdepartments {
		t.Fatalf("dept default grants failed: %+v %v", cfg, err)
	}
	// Department preserve existing grants on update
	cfg, err = svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopeDepartment, "d2", nil, false, false, target, true)
	if err != nil || cfg.Grants != nil {
		t.Fatalf("dept preserve grants failed: %+v %v", cfg, err)
	}
	// Explicit valid department grant
	cfg, err = svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopeDepartment, "d1", []accmodel.VisibilityGrantInput{
		{TargetType: accmodel.GrantTargetTypeDepartment, TargetID: "d2", IncludeSubdepartments: true},
	}, true, true, nil, false)
	if err != nil || len(cfg.Grants) != 1 {
		t.Fatalf("explicit dept grant failed: %+v %v", cfg, err)
	}
	// Explicit grant validation errors
	if _, err := svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopeDepartment, "d1", []accmodel.VisibilityGrantInput{
		{TargetType: "", TargetID: "d2"},
	}, true, true, nil, false); err == nil {
		t.Fatalf("expected empty target type error")
	}
	if _, err := svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopeDepartment, "d1", []accmodel.VisibilityGrantInput{
		{TargetType: accmodel.GrantTargetTypeDepartment, TargetID: ""},
	}, true, true, nil, false); err == nil {
		t.Fatalf("expected empty target id error")
	}
	if _, err := svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopeDepartment, "d1", []accmodel.VisibilityGrantInput{
		{TargetType: accmodel.GrantTargetTypeDepartment, TargetID: "d2"},
		{TargetType: accmodel.GrantTargetTypeDepartment, TargetID: "d2"},
	}, true, true, nil, false); err == nil {
		t.Fatalf("expected duplicate grant error")
	}
	if _, err := svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopeDepartment, "d1", []accmodel.VisibilityGrantInput{
		{TargetType: accmodel.GrantTargetTypeRole, TargetID: "member"},
	}, true, true, nil, false); err == nil {
		t.Fatalf("expected role grant forbidden for dept_admin")
	}
	if _, err := svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopeDepartment, "d1", []accmodel.VisibilityGrantInput{
		{TargetType: accmodel.GrantTargetTypeDepartment, TargetID: "d999"},
	}, true, true, nil, false); err == nil {
		t.Fatalf("expected unmanaged dept grant forbidden")
	}

	// SuperAdmin role grant + unknown role + invalid grant type + missing dept
	userRole = "super_admin"
	cfg, err = svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopeDepartment, "d1", []accmodel.VisibilityGrantInput{
		{TargetType: accmodel.GrantTargetTypeRole, TargetID: "member"},
	}, true, true, nil, false)
	if err != nil || len(cfg.Grants) != 1 {
		t.Fatalf("super_admin role grant failed: %+v %v", cfg, err)
	}
	if _, err := svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopeDepartment, "d1", []accmodel.VisibilityGrantInput{
		{TargetType: accmodel.GrantTargetTypeRole, TargetID: "bad_role"},
	}, true, true, nil, false); err == nil {
		t.Fatalf("expected invalid role error")
	}
	if _, err := svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopeDepartment, "d1", []accmodel.VisibilityGrantInput{
		{TargetType: accmodel.GrantTargetType("weird"), TargetID: "x"},
	}, true, true, nil, false); err == nil {
		t.Fatalf("expected invalid grant type error")
	}
	if _, err := svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopeDepartment, "d1", []accmodel.VisibilityGrantInput{
		{TargetType: accmodel.GrantTargetTypeDepartment, TargetID: "d_missing"},
	}, true, true, nil, false); err == nil {
		t.Fatalf("expected department_not_found")
	}

	// WithDB, ReplaceResourceGrants, DeleteResourceGrants, ListGrantsForResources(empty)
	bound := svc.WithDB(db)
	saved, err := bound.ReplaceResourceGrants(accmodel.ResourceTypeSkill, "s1", []accmodel.VisibilityGrantInput{
		{TargetType: accmodel.GrantTargetTypeDepartment, TargetID: "d1", IncludeSubdepartments: true},
	})
	if err != nil || len(saved) != 1 {
		t.Fatalf("ReplaceResourceGrants failed: %+v %v", saved, err)
	}
	if savedEmpty, err := bound.ReplaceResourceGrants(accmodel.ResourceTypeSkill, "s1", nil); err != nil || len(savedEmpty) != 0 {
		t.Fatalf("ReplaceResourceGrants empty failed: %+v %v", savedEmpty, err)
	}
	if err := bound.DeleteResourceGrants(accmodel.ResourceTypeSkill, "s1"); err != nil {
		t.Fatalf("DeleteResourceGrants failed: %v", err)
	}
	if gm, err := bound.ListGrantsForResources(accmodel.ResourceTypeSkill, nil); err != nil || len(gm) != 0 {
		t.Fatalf("ListGrantsForResources empty failed")
	}

	// Inactive user snapshot
	userStatus = "disabled"
	snapDisabled, err := svc.GetUserSnapshot("u1")
	if err != nil || snapDisabled == nil || snapDisabled.IsActive {
		t.Fatalf("expected inactive snapshot: %+v %v", snapDisabled, err)
	}
	if err := svc.RequireManageable("u1", target, "skill_not_found"); err == nil {
		t.Fatalf("expected error for disabled user")
	}
	if _, err := svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeSkill, accmodel.VisibilityScopePersonal, "", nil, false, true, nil, false); err == nil {
		t.Fatalf("expected forbidden for disabled user")
	}
}
