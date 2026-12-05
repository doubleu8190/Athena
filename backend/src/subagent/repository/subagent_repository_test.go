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

	"athena-golang/src/subagent/entity"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type samRes struct{ n int64 }

func (r samRes) LastInsertId() (int64, error) { return 0, nil }
func (r samRes) RowsAffected() (int64, error) { return r.n, nil }

type samRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *samRows) Columns() []string { return r.cols }
func (r *samRows) Close() error      { return nil }
func (r *samRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type samH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	samOnce sync.Once
	samMu   sync.Mutex
	samHs   = map[string]*samH{}
)

type samDrv struct{}

func (d *samDrv) Open(dsn string) (driver.Conn, error) {
	samMu.Lock()
	h := samHs[dsn]
	samMu.Unlock()
	return &samConn{h: h}, nil
}

type samConn struct{ h *samH }

func (c *samConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *samConn) Close() error                        { return nil }
func (c *samConn) Begin() (driver.Tx, error)           { return &samTx{}, nil }
func (c *samConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &samTx{}, nil
}
func (c *samConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return samRes{n: 1}, nil
}
func (c *samConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &samRows{}, nil
}

type samTx struct{}

func (t *samTx) Commit() error   { return nil }
func (t *samTx) Rollback() error { return nil }

func TestSubagentRepository(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	found := true
	samOnce.Do(func() { sql.Register("subagent_repository_mock_pg", &samDrv{}) })
	samMu.Lock()
	samHs[t.Name()] = &samH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			if strings.Contains(strings.ToLower(q), "count(*)") {
				return &samRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			}
			if !found {
				return &samRows{cols: []string{"id"}}, nil
			}
			return &samRows{
				cols: []string{"id", "slug", "name", "enabled", "visibility_scope", "version", "created_at", "updated_at"},
				data: [][]driver.Value{{"sa1", "res", "Research", true, "company", int64(1), now, now}},
			}, nil
		},
	}
	samMu.Unlock()
	t.Cleanup(func() { samMu.Lock(); delete(samHs, t.Name()); samMu.Unlock() })
	sqlDB, _ := sql.Open("subagent_repository_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	m := NewSubagentRepository(db).WithDB(db)
	_ = m.Insert(&entity.SubagentEntity{ID: "sa1", Slug: "res", Name: "Research", CreatedAt: now, UpdatedAt: now})
	_ = m.UpdateByID(&entity.SubagentEntity{ID: "sa1", Slug: "res", Name: "Research", CreatedAt: now, UpdatedAt: now})
	if r, err := m.SelectByID("sa1"); err != nil || r == nil {
		t.Fatalf("SelectByID: %v", err)
	}
	if r, err := m.SelectByIDForUpdate("sa1"); err != nil || r == nil {
		t.Fatalf("SelectByIDForUpdate: %v", err)
	}
	en := true
	if rows, err := m.ListNotDeleted(&en); err != nil || len(rows) != 1 {
		t.Fatalf("ListNotDeleted: %v", err)
	}
	if cnt, err := m.CountActiveBySlug("res", "sa2"); err != nil || cnt != 1 {
		t.Fatalf("CountActiveBySlug: %d %v", cnt, err)
	}

	found = false
	if r, err := m.SelectByID("x"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := m.SelectByIDForUpdate("x"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
}
