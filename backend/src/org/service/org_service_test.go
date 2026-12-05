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

	authrepository "athena-golang/src/auth/repository"
	orgentity "athena-golang/src/org/entity"
	orgrepository "athena-golang/src/org/repository"
	orgmodel "athena-golang/src/org/model"
	secmodel "athena-golang/src/security/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type osRes struct{ n int64 }

func (r osRes) LastInsertId() (int64, error) { return 0, nil }
func (r osRes) RowsAffected() (int64, error) { return r.n, nil }

type osRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *osRows) Columns() []string { return r.cols }
func (r *osRows) Close() error      { return nil }
func (r *osRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type osHandler struct {
	queryFn func(q string, args []driver.NamedValue) (driver.Rows, error)
}

var (
	osOnce sync.Once
	osMu   sync.Mutex
	osHs   = map[string]*osHandler{}
)

type osDrv struct{}

func (d *osDrv) Open(dsn string) (driver.Conn, error) {
	osMu.Lock()
	h := osHs[dsn]
	osMu.Unlock()
	return &osConn{h: h}, nil
}

type osConn struct{ h *osHandler }

func (c *osConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *osConn) Close() error                        { return nil }
func (c *osConn) Begin() (driver.Tx, error)           { return &osTx{}, nil }
func (c *osConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &osTx{}, nil
}
func (c *osConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return osRes{n: 1}, nil
}
func (c *osConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &osRows{}, nil
}

type osTx struct{}

func (t *osTx) Commit() error   { return nil }
func (t *osTx) Rollback() error { return nil }

func openOrgSvcDB(t *testing.T, h *osHandler) *gorm.DB {
	t.Helper()
	osOnce.Do(func() { sql.Register("org_svc_mock_pg", &osDrv{}) })
	osMu.Lock()
	osHs[t.Name()] = h
	osMu.Unlock()
	t.Cleanup(func() { osMu.Lock(); delete(osHs, t.Name()); osMu.Unlock() })
	sqlDB, _ := sql.Open("org_svc_mock_pg", t.Name())
	t.Cleanup(func() { _ = sqlDB.Close() })
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	return db
}

func TestOrgHelpersAndValidation(t *testing.T) {
	// ValidateAndOrderDepartments
	ordered, err := ValidateAndOrderDepartments([]orgmodel.RemoteDepartment{
		{ExternalID: "del", Name: "Deleted", IsDeleted: true},
		{ExternalID: "child", ParentExternalID: "root", Name: "Child", OrderIndex: 2},
		{ExternalID: "root", ParentExternalID: "0", Name: "  ", OrderIndex: 1},
		{ExternalID: "long", ParentExternalID: "root", Name: strings.Repeat("部门", 80), OrderIndex: 1},
	})
	if err != nil || len(ordered) != 3 || ordered[0].ExternalID != "root" || ordered[0].Name != "root" {
		t.Fatalf("ValidateAndOrderDepartments unexpected: %+v %v", ordered, err)
	}
	if _, err := ValidateAndOrderDepartments([]orgmodel.RemoteDepartment{{ExternalID: ""}}); err == nil {
		t.Fatalf("expected empty external id error")
	}
	if _, err := ValidateAndOrderDepartments([]orgmodel.RemoteDepartment{{ExternalID: "a"}, {ExternalID: "a"}}); err == nil {
		t.Fatalf("expected duplicate error")
	}
	if _, err := ValidateAndOrderDepartments([]orgmodel.RemoteDepartment{
		{ExternalID: "a", ParentExternalID: "b"},
		{ExternalID: "b", ParentExternalID: "a"},
	}); err == nil {
		t.Fatalf("expected cycle error")
	}
	// Depth exceeded
	deep := make([]orgmodel.RemoteDepartment, 0, MaxDepartmentDepth+2)
	for i := 0; i < MaxDepartmentDepth+2; i++ {
		parent := ""
		if i > 0 {
			parent = "d" + string(rune('a'+i-1))
		}
		deep = append(deep, orgmodel.RemoteDepartment{ExternalID: "d" + string(rune('a'+i)), ParentExternalID: parent, Name: "n"})
	}
	if _, err := ValidateAndOrderDepartments(deep); err == nil {
		t.Fatalf("expected depth exceeded error")
	}

	// mergeRemoteEmployees + combineEmployees + matchEmployee
	active, inactive := mergeRemoteEmployees([]orgmodel.RemoteEmployee{
		{UnionID: "", OpenID: ""},
		{OpenID: "op1", Name: "A", DepartmentExternalIDs: []string{"d1"}, IsActive: true},
		{UnionID: "un1", OpenID: "op1", Email: "a@b.c", DepartmentExternalIDs: []string{"d2"}, IsActive: true},
		{UnionID: "un2", OpenID: "op2", IsActive: false},
	})
	if len(active) != 1 || len(active[0].DepartmentExternalIDs) != 2 || len(inactive) != 1 {
		t.Fatalf("mergeRemoteEmployees unexpected: active=%+v inactive=%+v", active, inactive)
	}
	u1 := &orgentity.UserEntity{ID: "u1"}
	u2 := &orgentity.UserEntity{ID: "u2"}
	if matchEmployee(orgmodel.RemoteEmployee{UnionID: "un1"}, map[string]*orgentity.UserEntity{"un1": u1}, nil) != u1 {
		t.Fatalf("match by union failed")
	}
	if matchEmployee(orgmodel.RemoteEmployee{OpenID: "op2"}, nil, map[string]*orgentity.UserEntity{"op2": u2}) != u2 {
		t.Fatalf("match by open failed")
	}
	if matchEmployee(orgmodel.RemoteEmployee{OpenID: "none"}, nil, nil) != nil {
		t.Fatalf("expected nil match")
	}
	if normalizeOptionalEmail("bad") != "" || normalizeOptionalEmail(" A@B.C ") != "a@b.c" {
		t.Fatalf("normalizeOptionalEmail unexpected")
	}
	if strPtrOrNil("") != nil || *strPtrOrNil("x") != "x" {
		t.Fatalf("strPtrOrNil unexpected")
	}
}

func TestOrgServiceCRUDAndSeed(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	superAdminCount := int64(2)
	targetRole := "member"
	returnEmpty := false

	db := openOrgSvcDB(t, &osHandler{
		queryFn: func(q string, args []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			if strings.Contains(ql, "count(*)") {
				return &osRows{cols: []string{"count"}, data: [][]driver.Value{{superAdminCount}}}, nil
			}
			if returnEmpty {
				return &osRows{cols: []string{"id"}}, nil
			}
			switch {
			case strings.Contains(ql, `from "auth_sessions"`):
				return &osRows{
					cols: []string{"id", "user_id", "token_hash", "expires_at", "created_at"},
					data: [][]driver.Value{{"ses1", "admin1", "h", now.Add(time.Hour), now}},
				}, nil
			case strings.Contains(ql, `from "users"`):
				role := "super_admin"
				if strings.Contains(ql, "for update") {
					role = targetRole
				}
				return &osRows{
					cols: []string{"id", "email", "display_name", "status", "role", "auth_provider", "created_at", "updated_at"},
					data: [][]driver.Value{{"u1", "u1@corp.local", "User 1", "active", role, "local", now, now}},
				}, nil
			case strings.Contains(ql, `from "departments"`):
				return &osRows{
					cols: []string{"id", "external_id", "name", "path", "status", "created_at", "updated_at"},
					data: [][]driver.Value{{"d1", "ext1", "Eng", "/d1/", "active", now, now}},
				}, nil
			case strings.Contains(ql, `from "user_departments"`):
				return &osRows{
					cols: []string{"user_id", "department_id", "is_primary"},
					data: [][]driver.Value{{"u1", "d1", true}},
				}, nil
			case strings.Contains(ql, `from "dept_admin_scopes"`):
				return &osRows{
					cols: []string{"user_id", "department_id", "include_subdepartments", "created_at"},
					data: [][]driver.Value{{"u1", "d1", true, now}},
				}, nil
			}
			return &osRows{}, nil
		},
	})

	svc := NewOrgService(
		db,
		orgrepository.NewUserRepository(db),
		orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db),
		orgrepository.NewDeptAdminScopeRepository(db),
		authrepository.NewAuthSessionRepository(db),
		nil,
	)

	actor := &secmodel.AuthContext{SessionID: "ses1", User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	if _, err := svc.ListDepartments(nil, false); err == nil {
		t.Fatalf("expected forbidden for nil actor")
	}
	if depts, err := svc.ListDepartments(actor, false); err != nil || len(depts.Items) != 1 || depts.Items[0].UserCount != 1 {
		t.Fatalf("ListDepartments active failed: %+v %v", depts, err)
	}
	if depts, err := svc.ListDepartments(actor, true); err != nil || len(depts.Items) != 1 {
		t.Fatalf("ListDepartments all failed: %+v %v", depts, err)
	}

	// ListUsers with filters
	users, err := svc.ListUsers(actor, "d1", true, "super_admin", "active", "User", 1, 20)
	if err != nil || len(users.Items) != 1 {
		t.Fatalf("ListUsers failed: %+v %v", users, err)
	}
	if _, err := svc.ListUsers(actor, "d1", false, "bad_role", "", "", 1, 20); err == nil {
		t.Fatalf("expected bad role error")
	}
	if _, err := svc.ListUsers(actor, "", false, "", "bad_status", "", 1, 20); err == nil {
		t.Fatalf("expected bad status error")
	}

	// UpdateUserRole
	if _, err := svc.UpdateUserRole(actor, "u1", "bad", nil); err == nil {
		t.Fatalf("expected invalid role")
	}
	if _, err := svc.UpdateUserRole(actor, "u1", "dept_admin", nil); err == nil {
		t.Fatalf("expected dept_admin_departments_required")
	}
	if _, err := svc.UpdateUserRole(actor, "u1", "dept_admin", []orgmodel.ManagedDepartmentInput{{DepartmentID: "d1"}, {DepartmentID: "d1"}}); err == nil {
		t.Fatalf("expected duplicate_department_scope")
	}
	if _, err := svc.UpdateUserRole(actor, "u1", "dept_admin", []orgmodel.ManagedDepartmentInput{{DepartmentID: "d1", IncludeSubdepartments: true}}); err != nil {
		t.Fatalf("UpdateUserRole dept_admin failed: %v", err)
	}
	// Last super admin protected
	targetRole = "super_admin"
	superAdminCount = 1
	if _, err := svc.UpdateUserRole(actor, "u1", "member", nil); err == nil {
		t.Fatalf("expected last_super_admin_protected")
	}
	if _, err := svc.UpdateUserStatus(actor, "u1", "disabled"); err == nil {
		t.Fatalf("expected last_super_admin_protected on disable")
	}
	superAdminCount = 2
	if _, err := svc.UpdateUserStatus(actor, "u1", "disabled"); err != nil {
		t.Fatalf("UpdateUserStatus disable failed: %v", err)
	}
	if _, err := svc.UpdateUserStatus(actor, "u1", "bad"); err == nil {
		t.Fatalf("expected user_status_invalid")
	}

	// SyncFromFeishu when disabled
	if _, err := svc.SyncFromFeishu(actor); err == nil {
		t.Fatalf("expected feishu_not_enabled")
	}
	if _, err := svc.SyncFromFeishuSystem(); err == nil {
		t.Fatalf("expected feishu_not_enabled")
	}

	// GetUserOrgMembership & ListActiveMockUsers
	if mem, err := svc.GetUserOrgMembership("u1"); err != nil || len(mem.Departments) != 1 || len(mem.ManagedDepartmentIDs) != 1 {
		t.Fatalf("GetUserOrgMembership failed: %+v %v", mem, err)
	}
	if mocks, err := svc.ListActiveMockUsers(); err != nil || len(mocks) != 1 {
		t.Fatalf("ListActiveMockUsers failed: %+v %v", mocks, err)
	}

	// SeedMockOrganization (both empty insert path and existing skip path)
	returnEmpty = true
	if err := SeedMockOrganization(db); err != nil {
		t.Fatalf("SeedMockOrganization create failed: %v", err)
	}
	returnEmpty = false
	if err := SeedMockOrganization(db); err != nil {
		t.Fatalf("SeedMockOrganization idempotent failed: %v", err)
	}
}
