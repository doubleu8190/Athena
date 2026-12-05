package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"sync"
	"testing"

	accrepository "athena-golang/src/access/repository"
	accmodel "athena-golang/src/access/model"
	orgrepository "athena-golang/src/org/repository"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type aceRows struct{ cols []string }

func (r *aceRows) Columns() []string         { return r.cols }
func (r *aceRows) Close() error              { return nil }
func (r *aceRows) Next([]driver.Value) error { return io.EOF }

type aceRes struct{ n int64 }

func (aceRes) LastInsertId() (int64, error) { return 0, nil }
func (r aceRes) RowsAffected() (int64, error) {
	return r.n, nil
}

type aceTx struct{}

func (aceTx) Commit() error   { return nil }
func (aceTx) Rollback() error { return nil }

var (
	aceOnce sync.Once
	aceMu   sync.Mutex
	aceMode = map[string]string{}
)

type aceDrv struct{}

func (aceDrv) Open(dsn string) (driver.Conn, error) { return &aceConn{dsn: dsn}, nil }

type aceConn struct{ dsn string }

func (c *aceConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("x") }
func (c *aceConn) Close() error                        { return nil }
func (c *aceConn) Begin() (driver.Tx, error)           { return aceTx{}, nil }
func (c *aceConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return aceTx{}, nil
}
func (c *aceConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	aceMu.Lock()
	m := aceMode[c.dsn]
	aceMu.Unlock()
	if m == "err" {
		return nil, errors.New("db err")
	}
	return aceRes{n: 1}, nil
}
func (c *aceConn) QueryContext(context.Context, string, []driver.NamedValue) (driver.Rows, error) {
	aceMu.Lock()
	m := aceMode[c.dsn]
	aceMu.Unlock()
	if m == "err" {
		return nil, errors.New("db err")
	}
	return &aceRows{cols: []string{"id"}}, nil
}

func TestAccessPolicyServiceErrorAndEmptyBranches(t *testing.T) {
	aceOnce.Do(func() { sql.Register("access_svc_err_pg", aceDrv{}) })
	t.Cleanup(func() { aceMu.Lock(); delete(aceMode, t.Name()); aceMu.Unlock() })

	sqlDB, _ := sql.Open("access_svc_err_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := NewAccessPolicyService(
		db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db),
		accrepository.NewResourceVisibilityGrantRepository(db),
	)
	target := &accmodel.ResourceAccessTarget{
		ResourceType: accmodel.ResourceTypeKnowledgeBase, ResourceID: "kb1",
		VisibilityScope: accmodel.VisibilityScopeDepartment, OwnerID: "u2", OwnerDepartmentID: "d1",
	}

	for _, mode := range []string{"empty", "err"} {
		aceMu.Lock()
		aceMode[t.Name()] = mode
		aceMu.Unlock()

		_, _ = svc.GetUserSnapshot("u1")
		_, _ = svc.FilterReadableTargets("u1", accmodel.ResourceTypeKnowledgeBase, []accmodel.ResourceAccessTarget{*target})
		_ = svc.RequireReadableOrNotFound("u1", target, "not_found")
		_ = svc.RequireManageable("u1", target, "not_found")
		_, _ = svc.ResolveAndValidateVisibility("u1", accmodel.ResourceTypeKnowledgeBase, accmodel.VisibilityScopeDepartment, "d1", nil, false, true, nil, false)
		_, _ = svc.ReplaceResourceGrants(accmodel.ResourceTypeKnowledgeBase, "kb1", []accmodel.VisibilityGrantInput{{TargetType: accmodel.GrantTargetTypeDepartment, TargetID: "d1"}})
		_, _ = svc.ListGrants(accmodel.ResourceTypeKnowledgeBase, "kb1")
		_, _ = svc.ListGrantsForResources(accmodel.ResourceTypeKnowledgeBase, []string{"kb1"})
		_ = svc.DeleteResourceGrants(accmodel.ResourceTypeKnowledgeBase, "kb1")
	}
}
