package repository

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

	"athena-golang/src/org/entity"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type omRes struct{ n int64 }

func (r omRes) LastInsertId() (int64, error) { return 0, nil }
func (r omRes) RowsAffected() (int64, error) { return r.n, nil }

type omRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *omRows) Columns() []string { return r.cols }
func (r *omRows) Close() error      { return nil }
func (r *omRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type omHandler struct {
	queryFn func(q string, args []driver.NamedValue) (driver.Rows, error)
}

var (
	omOnce sync.Once
	omMu   sync.Mutex
	omHs   = map[string]*omHandler{}
)

type omDrv struct{}

func (d *omDrv) Open(dsn string) (driver.Conn, error) {
	omMu.Lock()
	h := omHs[dsn]
	omMu.Unlock()
	return &omConn{h: h}, nil
}

type omConn struct{ h *omHandler }

func (c *omConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *omConn) Close() error                        { return nil }
func (c *omConn) Begin() (driver.Tx, error)           { return &omTx{}, nil }
func (c *omConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &omTx{}, nil
}
func (c *omConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return omRes{n: 1}, nil
}
func (c *omConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &omRows{}, nil
}

type omTx struct{}

func (t *omTx) Commit() error   { return nil }
func (t *omTx) Rollback() error { return nil }

func openOrgRepositoryDB(t *testing.T, h *omHandler) *gorm.DB {
	t.Helper()
	omOnce.Do(func() { sql.Register("org_repository_mock_pg", &omDrv{}) })
	omMu.Lock()
	omHs[t.Name()] = h
	omMu.Unlock()
	t.Cleanup(func() { omMu.Lock(); delete(omHs, t.Name()); omMu.Unlock() })
	sqlDB, _ := sql.Open("org_repository_mock_pg", t.Name())
	t.Cleanup(func() { _ = sqlDB.Close() })
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	return db
}

func TestOrgRepositories(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	found := true
	db := openOrgRepositoryDB(t, &omHandler{
		queryFn: func(q string, args []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			if strings.Contains(ql, "count(*)") {
				return &omRows{cols: []string{"count"}, data: [][]driver.Value{{int64(2)}}}, nil
			}
			if !found {
				return &omRows{cols: []string{"id"}}, nil
			}
			switch {
			case strings.Contains(ql, `from "users"`):
				return &omRows{
					cols: []string{"id", "status", "role", "auth_provider", "created_at", "updated_at"},
					data: [][]driver.Value{{"u1", "active", "super_admin", "local", now, now}},
				}, nil
			case strings.Contains(ql, `from "departments"`):
				return &omRows{
					cols: []string{"id", "external_id", "name", "path", "status", "created_at", "updated_at"},
					data: [][]driver.Value{{"d1", "ext1", "Eng", "/d1/", "active", now, now}},
				}, nil
			case strings.Contains(ql, `from "user_departments"`):
				return &omRows{
					cols: []string{"user_id", "department_id", "is_primary"},
					data: [][]driver.Value{{"u1", "d1", true}},
				}, nil
			case strings.Contains(ql, `from "dept_admin_scopes"`):
				return &omRows{
					cols: []string{"user_id", "department_id", "include_subdepartments", "created_at"},
					data: [][]driver.Value{{"u1", "d1", true, now}},
				}, nil
			}
			return &omRows{}, nil
		},
	})

	// UserRepository
	um := NewUserRepository(db).WithDB(db)
	if um.DB() != db {
		t.Fatalf("DB mismatch")
	}
	_ = um.Insert(&entity.UserEntity{ID: "u1", Status: "active", Role: "member", AuthProvider: "local", CreatedAt: now, UpdatedAt: now})
	_ = um.UpdateByID(&entity.UserEntity{ID: "u1", Status: "active", Role: "member", AuthProvider: "local", CreatedAt: now, UpdatedAt: now})
	if u, err := um.SelectByID("u1"); err != nil || u == nil {
		t.Fatalf("SelectByID: %v", err)
	}
	if u, err := um.SelectActiveOrNotDeletedByID("u1"); err != nil || u == nil {
		t.Fatalf("SelectActiveOrNotDeletedByID: %v", err)
	}
	if u, err := um.SelectActiveByID("u1"); err != nil || u == nil {
		t.Fatalf("SelectActiveByID: %v", err)
	}
	if u, err := um.SelectByEmailNotDeleted("a@b"); err != nil || u == nil {
		t.Fatalf("SelectByEmailNotDeleted: %v", err)
	}
	if u, err := um.SelectByEmailNotDeletedForUpdate("a@b"); err != nil || u == nil {
		t.Fatalf("SelectByEmailNotDeletedForUpdate: %v", err)
	}
	if u, err := um.SelectByIDForUpdate("u1"); err != nil || u == nil {
		t.Fatalf("SelectByIDForUpdate: %v", err)
	}
	if cnt, err := um.CountActiveSuperAdminsForUpdate(); err != nil || cnt != 2 {
		t.Fatalf("CountActiveSuperAdminsForUpdate: %d %v", cnt, err)
	}
	if rows, err := um.ListAllNotDeleted(); err != nil || len(rows) != 1 {
		t.Fatalf("ListAllNotDeleted: %v", err)
	}
	if rows, err := um.ListActiveNotDeleted(); err != nil || len(rows) != 1 {
		t.Fatalf("ListActiveNotDeleted: %v", err)
	}
	if rows, err := um.ListActiveMockUsers(); err != nil || len(rows) != 1 {
		t.Fatalf("ListActiveMockUsers: %v", err)
	}

	// DepartmentRepository
	dm := NewDepartmentRepository(db).WithDB(db)
	if dm.DB() != db {
		t.Fatalf("DB mismatch")
	}
	_ = dm.Insert(&entity.DepartmentEntity{ID: "d1", ExternalID: "e1", Name: "Eng", Path: "/d1/", Status: "active", CreatedAt: now, UpdatedAt: now})
	_ = dm.UpdateByID(&entity.DepartmentEntity{ID: "d1", ExternalID: "e1", Name: "Eng", Path: "/d1/", Status: "active", CreatedAt: now, UpdatedAt: now})
	if d, err := dm.SelectByID("d1"); err != nil || d == nil {
		t.Fatalf("SelectByID: %v", err)
	}
	if rows, err := dm.ListAll(); err != nil || len(rows) != 1 {
		t.Fatalf("ListAll: %v", err)
	}
	if rows, err := dm.ListAllActive(); err != nil || len(rows) != 1 {
		t.Fatalf("ListAllActive: %v", err)
	}
	if rows, err := dm.ListActiveByIDs(nil); err != nil || rows != nil {
		t.Fatalf("ListActiveByIDs nil")
	}
	if rows, err := dm.ListActiveByIDs([]string{"d1"}); err != nil || len(rows) != 1 {
		t.Fatalf("ListActiveByIDs: %v", err)
	}

	// UserDepartmentRepository
	udm := NewUserDepartmentRepository(db).WithDB(db)
	_ = udm.Insert(&entity.UserDepartmentEntity{UserID: "u1", DepartmentID: "d1", IsPrimary: true})
	_ = udm.DeleteByUserID("u1")
	if rows, err := udm.ListAll(); err != nil || len(rows) != 1 {
		t.Fatalf("ListAll: %v", err)
	}
	if rows, err := udm.ListByUserID("u1"); err != nil || len(rows) != 1 {
		t.Fatalf("ListByUserID: %v", err)
	}
	if rows, err := udm.ListByUserIDs(nil); err != nil || rows != nil {
		t.Fatalf("ListByUserIDs nil")
	}
	if rows, err := udm.ListByUserIDs([]string{"u1"}); err != nil || len(rows) != 1 {
		t.Fatalf("ListByUserIDs: %v", err)
	}
	if rows, err := udm.ListByDepartmentIDs(nil); err != nil || rows != nil {
		t.Fatalf("ListByDepartmentIDs nil")
	}
	if rows, err := udm.ListByDepartmentIDs([]string{"d1"}); err != nil || len(rows) != 1 {
		t.Fatalf("ListByDepartmentIDs: %v", err)
	}

	// DeptAdminScopeRepository
	sm := NewDeptAdminScopeRepository(db).WithDB(db)
	_ = sm.Insert(&entity.DeptAdminScopeEntity{UserID: "u1", DepartmentID: "d1", IncludeSubdepartments: true, CreatedAt: now})
	_ = sm.DeleteByUserID("u1")
	if rows, err := sm.ListByUserID("u1"); err != nil || len(rows) != 1 {
		t.Fatalf("ListByUserID: %v", err)
	}
	if rows, err := sm.ListByUserIDs(nil); err != nil || rows != nil {
		t.Fatalf("ListByUserIDs nil")
	}
	if rows, err := sm.ListByUserIDs([]string{"u1"}); err != nil || len(rows) != 1 {
		t.Fatalf("ListByUserIDs: %v", err)
	}

	// Not found branches
	found = false
	if u, err := um.SelectByID("x"); err != nil || u != nil {
		t.Fatalf("expected nil")
	}
	if u, err := um.SelectActiveOrNotDeletedByID("x"); err != nil || u != nil {
		t.Fatalf("expected nil")
	}
	if u, err := um.SelectActiveByID("x"); err != nil || u != nil {
		t.Fatalf("expected nil")
	}
	if u, err := um.SelectByEmailNotDeleted("x"); err != nil || u != nil {
		t.Fatalf("expected nil")
	}
	if u, err := um.SelectByEmailNotDeletedForUpdate("x"); err != nil || u != nil {
		t.Fatalf("expected nil")
	}
	if u, err := um.SelectByIDForUpdate("x"); err != nil || u != nil {
		t.Fatalf("expected nil")
	}
	if d, err := dm.SelectByID("x"); err != nil || d != nil {
		t.Fatalf("expected nil")
	}
}
