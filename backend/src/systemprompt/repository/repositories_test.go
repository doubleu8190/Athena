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

	"athena-golang/src/systemprompt/entity"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type spmRes struct{ n int64 }

func (r spmRes) LastInsertId() (int64, error) { return 0, nil }
func (r spmRes) RowsAffected() (int64, error) { return r.n, nil }

type spmRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *spmRows) Columns() []string { return r.cols }
func (r *spmRows) Close() error      { return nil }
func (r *spmRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type spmH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	spmOnce sync.Once
	spmMu   sync.Mutex
	spmHs   = map[string]*spmH{}
)

type spmDrv struct{}

func (d *spmDrv) Open(dsn string) (driver.Conn, error) {
	spmMu.Lock()
	h := spmHs[dsn]
	spmMu.Unlock()
	return &spmConn{h: h}, nil
}

type spmConn struct{ h *spmH }

func (c *spmConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *spmConn) Close() error                        { return nil }
func (c *spmConn) Begin() (driver.Tx, error)           { return &spmTx{}, nil }
func (c *spmConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &spmTx{}, nil
}
func (c *spmConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return spmRes{n: 1}, nil
}
func (c *spmConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &spmRows{}, nil
}

type spmTx struct{}

func (t *spmTx) Commit() error   { return nil }
func (t *spmTx) Rollback() error { return nil }

func TestSystemPromptRepositories(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	found := true
	spmOnce.Do(func() { sql.Register("sp_repository_mock_pg", &spmDrv{}) })
	spmMu.Lock()
	spmHs[t.Name()] = &spmH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			if strings.Contains(ql, "count(*)") {
				return &spmRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			}
			if !found {
				return &spmRows{cols: []string{"id"}}, nil
			}
			if strings.Contains(ql, "system_prompt_settings") {
				return &spmRows{cols: []string{"kind", "current_version_id"}, data: [][]driver.Value{{"main", "v1"}}}, nil
			}
			return &spmRows{cols: []string{"id", "kind", "content", "created_at"}, data: [][]driver.Value{{"v1", "main", "hi", now}}}, nil
		},
	}
	spmMu.Unlock()
	t.Cleanup(func() { spmMu.Lock(); delete(spmHs, t.Name()); spmMu.Unlock() })
	sqlDB, _ := sql.Open("sp_repository_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	sm := NewSystemPromptSettingRepository(db).WithDB(db)
	if r, err := sm.SelectByKind("main"); err != nil || r == nil {
		t.Fatalf("SelectByKind: %v", err)
	}
	if r, err := sm.SelectByKindForUpdate("main"); err != nil || r == nil {
		t.Fatalf("SelectByKindForUpdate: %v", err)
	}
	_ = sm.UpdateCurrentVersionID("main", "v2")

	vm := NewSystemPromptVersionRepository(db).WithDB(db)
	_ = vm.Insert(&entity.SystemPromptVersionEntity{ID: "v1", Kind: "main", Content: "hi", CreatedAt: now})
	if r, err := vm.SelectByIDAndKind("v1", "main"); err != nil || r == nil {
		t.Fatalf("SelectByIDAndKind: %v", err)
	}
	if rows, tot, err := vm.ListByKindPaged("main", 1, 10); err != nil || tot != 1 || len(rows) != 1 {
		t.Fatalf("ListByKindPaged: %d %v", tot, err)
	}

	found = false
	if r, err := sm.SelectByKind("x"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := sm.SelectByKindForUpdate("x"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := vm.SelectByIDAndKind("x", "main"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
}
