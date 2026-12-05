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

	"athena-golang/src/mcp/entity"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type mmRes struct{ n int64 }

func (r mmRes) LastInsertId() (int64, error) { return 0, nil }
func (r mmRes) RowsAffected() (int64, error) { return r.n, nil }

type mmRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *mmRows) Columns() []string { return r.cols }
func (r *mmRows) Close() error      { return nil }
func (r *mmRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type mmHandler struct {
	queryFn func(q string, args []driver.NamedValue) (driver.Rows, error)
}

var (
	mmOnce sync.Once
	mmMu   sync.Mutex
	mmHs   = map[string]*mmHandler{}
)

type mmDrv struct{}

func (d *mmDrv) Open(dsn string) (driver.Conn, error) {
	mmMu.Lock()
	h := mmHs[dsn]
	mmMu.Unlock()
	return &mmConn{h: h}, nil
}

type mmConn struct{ h *mmHandler }

func (c *mmConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *mmConn) Close() error                        { return nil }
func (c *mmConn) Begin() (driver.Tx, error)           { return &mmTx{}, nil }
func (c *mmConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &mmTx{}, nil
}
func (c *mmConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return mmRes{n: 1}, nil
}
func (c *mmConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &mmRows{}, nil
}

type mmTx struct{}

func (t *mmTx) Commit() error   { return nil }
func (t *mmTx) Rollback() error { return nil }

func TestMcpRepositories(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	found := true
	mmOnce.Do(func() { sql.Register("mcp_repository_mock_pg", &mmDrv{}) })
	mmMu.Lock()
	mmHs[t.Name()] = &mmHandler{
		queryFn: func(q string, args []driver.NamedValue) (driver.Rows, error) {
			if !found {
				return &mmRows{cols: []string{"id"}}, nil
			}
			if strings.Contains(strings.ToLower(q), `from "mcp_tools"`) {
				return &mmRows{
					cols: []string{"id", "server_id", "remote_name", "model_name", "description", "created_at"},
					data: [][]driver.Value{{"t1", "s1", "echo", "mcp_s1_echo", "d", now}},
				}, nil
			}
			return &mmRows{
				cols: []string{"id", "name", "transport", "enabled", "visibility_scope", "config_version", "created_at", "updated_at"},
				data: [][]driver.Value{{"s1", "Srv", "stdio", true, "company", int64(1), now, now}},
			}, nil
		},
	}
	mmMu.Unlock()
	t.Cleanup(func() { mmMu.Lock(); delete(mmHs, t.Name()); mmMu.Unlock() })
	sqlDB, _ := sql.Open("mcp_repository_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	sm := NewMcpServerRepository(db).WithDB(db)
	_ = sm.Insert(&entity.McpServerEntity{ID: "s1", CreatedAt: now, UpdatedAt: now})
	_ = sm.UpdateByID(&entity.McpServerEntity{ID: "s1", CreatedAt: now, UpdatedAt: now})
	if s, err := sm.SelectByID("s1"); err != nil || s == nil {
		t.Fatalf("SelectByID: %v", err)
	}
	if s, err := sm.SelectByIDForUpdate("s1"); err != nil || s == nil {
		t.Fatalf("SelectByIDForUpdate: %v", err)
	}
	en := true
	if rows, err := sm.ListActive(&en); err != nil || len(rows) != 1 {
		t.Fatalf("ListActive: %v", err)
	}

	tm := NewMcpToolRepository(db).WithDB(db)
	_ = tm.Insert(&entity.McpToolEntity{ID: "t1", ServerID: "s1", CreatedAt: now})
	_ = tm.UpdateByID(&entity.McpToolEntity{ID: "t1", ServerID: "s1", CreatedAt: now})
	_ = tm.UpdateDiscoveredFields(&entity.McpToolEntity{ID: "t1", Description: "d"})
	_ = tm.DeleteByIDs(nil)
	_ = tm.DeleteByIDs([]string{"t1"})
	_ = tm.DeleteByServerID("s1")
	if r, err := tm.SelectByID("t1"); err != nil || r == nil {
		t.Fatalf("SelectByID: %v", err)
	}
	if rows, err := tm.ListByServerID("s1"); err != nil || len(rows) != 1 {
		t.Fatalf("ListByServerID: %v", err)
	}
	if rows, err := tm.ListByServerIDs(nil); err != nil || rows != nil {
		t.Fatalf("ListByServerIDs nil")
	}
	if rows, err := tm.ListByServerIDs([]string{"s1"}); err != nil || len(rows) != 1 {
		t.Fatalf("ListByServerIDs: %v", err)
	}
	if rows, err := tm.ListByIDs(nil); err != nil || rows != nil {
		t.Fatalf("ListByIDs nil")
	}
	if rows, err := tm.ListByIDs([]string{"t1"}); err != nil || len(rows) != 1 {
		t.Fatalf("ListByIDs: %v", err)
	}

	found = false
	if s, err := sm.SelectByID("x"); err != nil || s != nil {
		t.Fatalf("expected nil")
	}
	if s, err := sm.SelectByIDForUpdate("x"); err != nil || s != nil {
		t.Fatalf("expected nil")
	}
	if r, err := tm.SelectByID("x"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
}
