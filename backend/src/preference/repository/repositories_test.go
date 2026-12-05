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

	"athena-golang/src/preference/entity"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type prRes struct{ n int64 }

func (r prRes) LastInsertId() (int64, error) { return 0, nil }
func (r prRes) RowsAffected() (int64, error) { return r.n, nil }

type prRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *prRows) Columns() []string { return r.cols }
func (r *prRows) Close() error      { return nil }
func (r *prRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type prH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	prOnce sync.Once
	prMu   sync.Mutex
	prHs   = map[string]*prH{}
)

type prDrv struct{}

func (d *prDrv) Open(dsn string) (driver.Conn, error) {
	prMu.Lock()
	h := prHs[dsn]
	prMu.Unlock()
	return &prConn{h: h}, nil
}

type prConn struct{ h *prH }

func (c *prConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *prConn) Close() error                        { return nil }
func (c *prConn) Begin() (driver.Tx, error)           { return &prTx{}, nil }
func (c *prConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &prTx{}, nil
}
func (c *prConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return prRes{n: 1}, nil
}
func (c *prConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &prRows{}, nil
}

type prTx struct{}

func (t *prTx) Commit() error   { return nil }
func (t *prTx) Rollback() error { return nil }

func TestPreferenceRepositories(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	found := true
	prOnce.Do(func() { sql.Register("pref_repository_mock_pg", &prDrv{}) })
	prMu.Lock()
	prHs[t.Name()] = &prH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			if strings.Contains(ql, "count(*)") {
				return &prRows{cols: []string{"count"}, data: [][]driver.Value{{int64(2)}}}, nil
			}
			if !found {
				return &prRows{cols: []string{"id"}}, nil
			}
			if strings.Contains(ql, "user_work_profiles") {
				return &prRows{cols: []string{"user_id", "custom_instructions", "memory_enabled", "updated_at"}, data: [][]driver.Value{{"u1", "hi", true, now}}}, nil
			}
			return &prRows{cols: []string{"id", "user_id", "content", "source", "created_at", "updated_at"}, data: [][]driver.Value{{"m1", "u1", "go", "manual", now, now}}}, nil
		},
	}
	prMu.Unlock()
	t.Cleanup(func() { prMu.Lock(); delete(prHs, t.Name()); prMu.Unlock() })
	sqlDB, _ := sql.Open("pref_repository_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	pm := NewUserWorkProfileRepository(db).WithDB(db)
	_ = pm.Insert(&entity.UserWorkProfileEntity{UserID: "u1", UpdatedAt: now})
	_ = pm.UpdateByID(&entity.UserWorkProfileEntity{UserID: "u1", UpdatedAt: now})
	if r, err := pm.SelectByUserID("u1"); err != nil || r == nil {
		t.Fatalf("SelectByUserID: %v", err)
	}

	mm := NewUserMemoryRepository(db).WithDB(db)
	_ = mm.Insert(&entity.UserMemoryEntity{ID: "m1", UserID: "u1", CreatedAt: now, UpdatedAt: now})
	_ = mm.UpdateByID(&entity.UserMemoryEntity{ID: "m1", UserID: "u1", CreatedAt: now, UpdatedAt: now})
	_ = mm.DeleteByID("m1")
	if rows, err := mm.ListByUserID("u1"); err != nil || len(rows) != 1 {
		t.Fatalf("ListByUserID: %v", err)
	}
	if cnt, err := mm.CountByUserID("u1"); err != nil || cnt != 2 {
		t.Fatalf("CountByUserID: %d %v", cnt, err)
	}
	if r, err := mm.SelectByIDAndUserForUpdate("m1", "u1"); err != nil || r == nil {
		t.Fatalf("SelectByIDAndUserForUpdate: %v", err)
	}

	found = false
	if r, err := pm.SelectByUserID("x"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := mm.SelectByIDAndUserForUpdate("x", "u1"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
}
