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

	"athena-golang/src/project/entity"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type pmRes struct{ n int64 }

func (r pmRes) LastInsertId() (int64, error) { return 0, nil }
func (r pmRes) RowsAffected() (int64, error) { return r.n, nil }

type pmRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *pmRows) Columns() []string { return r.cols }
func (r *pmRows) Close() error      { return nil }
func (r *pmRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type pmH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	pmOnce sync.Once
	pmMu   sync.Mutex
	pmHs   = map[string]*pmH{}
)

type pmDrv struct{}

func (d *pmDrv) Open(dsn string) (driver.Conn, error) {
	pmMu.Lock()
	h := pmHs[dsn]
	pmMu.Unlock()
	return &pmConn{h: h}, nil
}

type pmConn struct{ h *pmH }

func (c *pmConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *pmConn) Close() error                        { return nil }
func (c *pmConn) Begin() (driver.Tx, error)           { return &pmTx{}, nil }
func (c *pmConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &pmTx{}, nil
}
func (c *pmConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return pmRes{n: 1}, nil
}
func (c *pmConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &pmRows{}, nil
}

type pmTx struct{}

func (t *pmTx) Commit() error   { return nil }
func (t *pmTx) Rollback() error { return nil }

func TestProjectRepository(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	found := true
	pmOnce.Do(func() { sql.Register("proj_repository_mock_pg", &pmDrv{}) })
	pmMu.Lock()
	pmHs[t.Name()] = &pmH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			if strings.Contains(strings.ToLower(q), "count(*)") {
				return &pmRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			}
			if !found {
				return &pmRows{cols: []string{"id"}}, nil
			}
			return &pmRows{
				cols: []string{"id", "owner_id", "name", "created_at", "updated_at"},
				data: [][]driver.Value{{"p1", "u1", "Proj", now, now}},
			}, nil
		},
	}
	pmMu.Unlock()
	t.Cleanup(func() { pmMu.Lock(); delete(pmHs, t.Name()); pmMu.Unlock() })
	sqlDB, _ := sql.Open("proj_repository_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	m := NewProjectRepository(db).WithDB(db)
	_ = m.Insert(&entity.ProjectEntity{ID: "p1", OwnerID: "u1", Name: "Proj", CreatedAt: now, UpdatedAt: now})
	if r, err := m.SelectActiveByIDAndOwner("p1", "u1"); err != nil || r == nil {
		t.Fatalf("SelectActiveByIDAndOwner: %v", err)
	}
	if r, err := m.SelectByIDAndOwnerForUpdate("p1", "u1"); err != nil || r == nil {
		t.Fatalf("SelectByIDAndOwnerForUpdate: %v", err)
	}
	if r, err := m.SelectActiveByIDAndOwnerForShare("p1", "u1"); err != nil || r == nil {
		t.Fatalf("SelectActiveByIDAndOwnerForShare: %v", err)
	}
	if rows, tot, err := m.ListActiveByOwnerPaged("u1", 1, 20); err != nil || tot != 1 || len(rows) != 1 {
		t.Fatalf("ListActiveByOwnerPaged: %d %v", tot, err)
	}
	_ = m.UpdateProjectFields(&entity.ProjectEntity{ID: "p1", OwnerID: "u1", Name: "P2", UpdatedAt: now})
	_ = m.SoftDelete("p1", "u1", now)
	_ = m.DeleteProjectKnowledgeBindings("p1", "u1")

	found = false
	if r, err := m.SelectActiveByIDAndOwner("x", "u1"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := m.SelectByIDAndOwnerForUpdate("x", "u1"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := m.SelectActiveByIDAndOwnerForShare("x", "u1"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
}
