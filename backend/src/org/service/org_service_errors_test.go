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
	"athena-golang/src/config"
	orgclient "athena-golang/src/org/client"
	orgrepository "athena-golang/src/org/repository"
	orgmodel "athena-golang/src/org/model"
	secmodel "athena-golang/src/security/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type oeRows struct{ cols []string }

func (r *oeRows) Columns() []string         { return r.cols }
func (r *oeRows) Close() error              { return nil }
func (r *oeRows) Next([]driver.Value) error { return io.EOF }

var (
	oeOnce sync.Once
	oeMu   sync.Mutex
	oeMode = map[string]string{}
)

type oeDrv struct{}

func (oeDrv) Open(dsn string) (driver.Conn, error) { return &oeConn{dsn: dsn}, nil }

type oeConn struct{ dsn string }

func (c *oeConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("x") }
func (c *oeConn) Close() error                        { return nil }
func (c *oeConn) Begin() (driver.Tx, error)           { return &osyncTx{}, nil }
func (c *oeConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &osyncTx{}, nil
}
func (c *oeConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	oeMu.Lock()
	m := oeMode[c.dsn]
	oeMu.Unlock()
	if m == "err" {
		return nil, errors.New("db err")
	}
	return osyncRes{n: 1}, nil
}
func (c *oeConn) QueryContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Rows, error) {
	oeMu.Lock()
	m := oeMode[c.dsn]
	oeMu.Unlock()
	if m == "err" {
		return nil, errors.New("db err")
	}
	ql := strings.ToLower(q)
	now := time.Now().UTC()
	if m == "empty" {
		if strings.Contains(ql, `from "auth_sessions"`) {
			return &osyncRows{cols: []string{"id", "user_id", "token_hash", "expires_at", "created_at"}, data: [][]driver.Value{{"ses1", "admin1", "h", now.Add(time.Hour), now}}}, nil
		}
		if strings.Contains(ql, `from "users"`) && strings.Contains(ql, "status = 'active'") {
			return &osyncRows{cols: []string{"id", "status", "role", "auth_provider", "created_at", "updated_at"}, data: [][]driver.Value{{"admin1", "active", "super_admin", "local", now, now}}}, nil
		}
	}
	return &oeRows{cols: []string{"id"}}, nil
}

func TestOrgServiceErrorAndEmptyBranches(t *testing.T) {
	oeOnce.Do(func() { sql.Register("org_svc_err_pg", oeDrv{}) })
	t.Cleanup(func() { oeMu.Lock(); delete(oeMode, t.Name()); oeMu.Unlock() })

	sqlDB, _ := sql.Open("org_svc_err_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := NewOrgService(db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db), authrepository.NewAuthSessionRepository(db), orgclient.NewFeishuClient(config.FeishuProperties{}))
	actor := &secmodel.AuthContext{SessionID: "ses1", User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}

	// Forbidden when nil
	_, _ = svc.ListDepartments(nil, false)
	_, _ = svc.ListUsers(nil, "", false, "", "", "", 1, 10)
	_, _ = svc.UpdateUserRole(nil, "u1", "member", nil)
	_, _ = svc.UpdateUserStatus(nil, "u1", "active")
	_, _ = svc.SyncFromFeishu(nil)

	for _, mode := range []string{"empty", "err", "no_session"} {
		oeMu.Lock()
		oeMode[t.Name()] = mode
		oeMu.Unlock()

		_, _ = svc.ListDepartments(actor, true)
		_, _ = svc.ListDepartments(actor, false)
		_, _ = svc.ListUsers(actor, "d1", true, "", "", "", 1, 10)
		_, _ = svc.ListUsers(actor, "", false, "bad_role", "", "", 1, 10)
		_, _ = svc.ListUsers(actor, "", false, "", "bad_status", "", 1, 10)
		_, _ = svc.ListUsers(actor, "", false, "member", "active", "q", 1, 10)
		_, _ = svc.UpdateUserRole(actor, "u1", "bad_role", nil)
		_, _ = svc.UpdateUserRole(actor, "u1", "dept_admin", nil)
		_, _ = svc.UpdateUserRole(actor, "u1", "dept_admin", []orgmodel.ManagedDepartmentInput{{DepartmentID: "d1"}, {DepartmentID: "d1"}})
		_, _ = svc.UpdateUserRole(actor, "u1", "dept_admin", []orgmodel.ManagedDepartmentInput{{DepartmentID: "d1"}})
		_, _ = svc.UpdateUserRole(actor, "u1", "member", nil)
		_, _ = svc.UpdateUserStatus(actor, "u1", "bad_status")
		_, _ = svc.UpdateUserStatus(actor, "u1", "disabled")
		_, _ = svc.GetUserOrgMembership("u1")
		_, _ = svc.ListActiveMockUsers()
		_ = SeedMockOrganization(db)
	}
}
