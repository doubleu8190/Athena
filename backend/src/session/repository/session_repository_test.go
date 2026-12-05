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

	"athena-golang/src/session/entity"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type smRes struct{ n int64 }

func (r smRes) LastInsertId() (int64, error) { return 0, nil }
func (r smRes) RowsAffected() (int64, error) { return r.n, nil }

type smRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *smRows) Columns() []string { return r.cols }
func (r *smRows) Close() error      { return nil }
func (r *smRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type smH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	smOnce sync.Once
	smMu   sync.Mutex
	smHs   = map[string]*smH{}
)

type smDrv struct{}

func (d *smDrv) Open(dsn string) (driver.Conn, error) {
	smMu.Lock()
	h := smHs[dsn]
	smMu.Unlock()
	return &smConn{h: h}, nil
}

type smConn struct{ h *smH }

func (c *smConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *smConn) Close() error                        { return nil }
func (c *smConn) Begin() (driver.Tx, error)           { return &smTx{}, nil }
func (c *smConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &smTx{}, nil
}
func (c *smConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return smRes{n: 1}, nil
}
func (c *smConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &smRows{}, nil
}

type smTx struct{}

func (t *smTx) Commit() error   { return nil }
func (t *smTx) Rollback() error { return nil }

func TestSessionRepository(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	found := true
	smOnce.Do(func() { sql.Register("sess_repository_mock_pg", &smDrv{}) })
	smMu.Lock()
	smHs[t.Name()] = &smH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			if strings.Contains(ql, "returning last_message_sequence") {
				return &smRows{cols: []string{"last_message_sequence"}, data: [][]driver.Value{{int64(5)}}}, nil
			}
			if strings.Contains(ql, "count(*)") {
				return &smRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			}
			if strings.Contains(ql, "select id from sessions") {
				return &smRows{cols: []string{"id"}, data: [][]driver.Value{{"s1"}}}, nil
			}
			if !found {
				return &smRows{cols: []string{"id"}}, nil
			}
			return &smRows{
				cols: []string{"id", "owner_id", "last_message_sequence", "created_at", "updated_at"},
				data: [][]driver.Value{{"s1", "u1", int64(2), now, now}},
			}, nil
		},
	}
	smMu.Unlock()
	t.Cleanup(func() { smMu.Lock(); delete(smHs, t.Name()); smMu.Unlock() })
	sqlDB, _ := sql.Open("sess_repository_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	m := NewSessionRepository(db).WithDB(db)
	_ = m.Insert(&entity.SessionEntity{ID: "s1", OwnerID: "u1", CreatedAt: now, UpdatedAt: now})
	if r, err := m.SelectByID("s1"); err != nil || r == nil {
		t.Fatalf("SelectByID: %v", err)
	}
	if r, err := m.SelectActiveByIDAndOwner("s1", "u1"); err != nil || r == nil {
		t.Fatalf("SelectActiveByIDAndOwner: %v", err)
	}
	if r, err := m.SelectByIDAndOwnerForUpdate("s1", "u1"); err != nil || r == nil {
		t.Fatalf("SelectByIDAndOwnerForUpdate: %v", err)
	}
	if r, err := m.SelectActiveByIDAndOwnerForUpdate("s1", "u1"); err != nil || r == nil {
		t.Fatalf("SelectActiveByIDAndOwnerForUpdate: %v", err)
	}
	if ids, err := m.SelectActiveSessionIDsByProjectForUpdate("u1", "p1"); err != nil || len(ids) != 1 {
		t.Fatalf("SelectActiveSessionIDsByProjectForUpdate: %v %v", ids, err)
	}
	if ok, err := m.HasActiveSessionForProject("u1", "p1"); err != nil || !ok {
		t.Fatalf("HasActiveSessionForProject: %v %v", ok, err)
	}
	_ = m.DetachProjectSessions("u1", "p1")
	if c, err := m.CountActiveRuns("s1"); err != nil || c != 1 {
		t.Fatalf("CountActiveRuns: %d %v", c, err)
	}
	if c, err := m.CountActiveRunsBySessionIDs(nil); err != nil || c != 0 {
		t.Fatalf("CountActiveRunsBySessionIDs nil")
	}
	if c, err := m.CountActiveRunsBySessionIDs([]string{"s1"}); err != nil || c != 1 {
		t.Fatalf("CountActiveRunsBySessionIDs: %d %v", c, err)
	}
	if rows, tot, err := m.ListActiveByOwnerPaged("u1", "p1", false, "hi%_", 1, 10); err != nil || tot != 1 || len(rows) != 1 {
		t.Fatalf("ListActiveByOwnerPaged: %d %v", tot, err)
	}
	if _, _, err := m.ListActiveByOwnerPaged("u1", "", true, "", 1, 10); err != nil {
		t.Fatalf("ListActiveByOwnerPaged unbound: %v", err)
	}
	_ = m.UpdateFields("s1", "u1", map[string]any{"title": "T"})
	if n, err := m.SetTitleIfEmpty("u1", "s1", "Auto", now); err != nil || n != 1 {
		t.Fatalf("SetTitleIfEmpty: %d %v", n, err)
	}
	if seq, err := m.IncrementSequence("s1", 1, now); err != nil || seq != 5 {
		t.Fatalf("IncrementSequence: %d %v", seq, err)
	}

	found = false
	if r, err := m.SelectByID("x"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := m.SelectActiveByIDAndOwner("x", "u1"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := m.SelectByIDAndOwnerForUpdate("x", "u1"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := m.SelectActiveByIDAndOwnerForUpdate("x", "u1"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
}
