package repository

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"sync"
	"testing"
	"time"

	"athena-golang/src/access/entity"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type mockSQLResult struct {
	rowsAffected int64
}

func (r mockSQLResult) LastInsertId() (int64, error) { return 0, nil }
func (r mockSQLResult) RowsAffected() (int64, error) { return r.rowsAffected, nil }

type mockSQLRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *mockSQLRows) Columns() []string { return r.cols }
func (r *mockSQLRows) Close() error      { return nil }
func (r *mockSQLRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type mockSQLHandler struct {
	queryFn func(query string, args []driver.NamedValue) (driver.Rows, error)
	execFn  func(query string, args []driver.NamedValue) (driver.Result, error)
}

var (
	mockDriverOnce sync.Once
	mockHandlersMu sync.Mutex
	mockHandlers   = map[string]*mockSQLHandler{}
)

type mockSQLDriver struct{}

func (d *mockSQLDriver) Open(dsn string) (driver.Conn, error) {
	mockHandlersMu.Lock()
	h := mockHandlers[dsn]
	mockHandlersMu.Unlock()
	return &mockSQLConn{h: h}, nil
}

type mockSQLConn struct{ h *mockSQLHandler }

func (c *mockSQLConn) Prepare(query string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *mockSQLConn) Close() error                              { return nil }
func (c *mockSQLConn) Begin() (driver.Tx, error)                 { return &mockSQLTx{}, nil }
func (c *mockSQLConn) BeginTx(ctx context.Context, opts driver.TxOptions) (driver.Tx, error) {
	return &mockSQLTx{}, nil
}
func (c *mockSQLConn) ExecContext(ctx context.Context, query string, args []driver.NamedValue) (driver.Result, error) {
	if c.h != nil && c.h.execFn != nil {
		return c.h.execFn(query, args)
	}
	return mockSQLResult{rowsAffected: 1}, nil
}
func (c *mockSQLConn) QueryContext(ctx context.Context, query string, args []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(query, args)
	}
	return &mockSQLRows{}, nil
}

type mockSQLTx struct{}

func (t *mockSQLTx) Commit() error   { return nil }
func (t *mockSQLTx) Rollback() error { return nil }

func openMockGormDB(t *testing.T, h *mockSQLHandler) *gorm.DB {
	t.Helper()
	mockDriverOnce.Do(func() {
		sql.Register("access_mock_pg", &mockSQLDriver{})
	})
	dsn := t.Name()
	mockHandlersMu.Lock()
	mockHandlers[dsn] = h
	mockHandlersMu.Unlock()
	t.Cleanup(func() {
		mockHandlersMu.Lock()
		delete(mockHandlers, dsn)
		mockHandlersMu.Unlock()
	})
	sqlDB, err := sql.Open("access_mock_pg", dsn)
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
	return db
}

func TestResourceVisibilityGrantRepository(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	var lastExec string
	var lastQuery string

	db := openMockGormDB(t, &mockSQLHandler{
		execFn: func(query string, args []driver.NamedValue) (driver.Result, error) {
			lastExec = query
			return mockSQLResult{rowsAffected: 1}, nil
		},
		queryFn: func(query string, args []driver.NamedValue) (driver.Rows, error) {
			lastQuery = query
			return &mockSQLRows{
				cols: []string{"id", "resource_type", "resource_id", "target_type", "target_id", "include_subdepartments", "created_at"},
				data: [][]driver.Value{
					{"g1", "skill", "s1", "department", "d1", true, now},
				},
			}, nil
		},
	})

	m := NewResourceVisibilityGrantRepository(db)
	m2 := m.WithDB(db)
	if m2 == nil || m2.db != db {
		t.Fatalf("WithDB returned invalid repository")
	}

	e := &entity.ResourceVisibilityGrantEntity{
		ID:                    "g1",
		ResourceType:          "skill",
		ResourceID:            "s1",
		TargetType:            "department",
		TargetID:              "d1",
		IncludeSubdepartments: true,
		CreatedAt:             now,
	}
	if err := m.Insert(e); err != nil {
		t.Fatalf("Insert failed: %v", err)
	}
	if lastExec == "" {
		t.Fatalf("expected exec query for Insert")
	}

	if err := m.DeleteByResource("skill", "s1"); err != nil {
		t.Fatalf("DeleteByResource failed: %v", err)
	}

	rows, err := m.ListByResource("skill", "s1")
	if err != nil || len(rows) != 1 || rows[0].ID != "g1" {
		t.Fatalf("ListByResource unexpected: rows=%+v err=%v", rows, err)
	}
	if lastQuery == "" {
		t.Fatalf("expected query for ListByResource")
	}

	empty, err := m.ListByResources("skill", nil)
	if err != nil || empty != nil {
		t.Fatalf("ListByResources empty unexpected: %+v %v", empty, err)
	}

	rows2, err := m.ListByResources("skill", []string{"s1", "s2"})
	if err != nil || len(rows2) != 1 || rows2[0].TargetID != "d1" {
		t.Fatalf("ListByResources unexpected: rows=%+v err=%v", rows2, err)
	}
}
