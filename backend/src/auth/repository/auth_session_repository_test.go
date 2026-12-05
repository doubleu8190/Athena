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

	"athena-golang/src/auth/entity"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type authRes struct{ n int64 }

func (r authRes) LastInsertId() (int64, error) { return 0, nil }
func (r authRes) RowsAffected() (int64, error) { return r.n, nil }

type authRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *authRows) Columns() []string { return r.cols }
func (r *authRows) Close() error      { return nil }
func (r *authRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type authSQLHandler struct {
	queryFn func(query string, args []driver.NamedValue) (driver.Rows, error)
	execFn  func(query string, args []driver.NamedValue) (driver.Result, error)
}

var (
	authDrvOnce sync.Once
	authHMu     sync.Mutex
	authHs      = map[string]*authSQLHandler{}
)

type authSQLDriver struct{}

func (d *authSQLDriver) Open(dsn string) (driver.Conn, error) {
	authHMu.Lock()
	h := authHs[dsn]
	authHMu.Unlock()
	return &authSQLConn{h: h}, nil
}

type authSQLConn struct{ h *authSQLHandler }

func (c *authSQLConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *authSQLConn) Close() error                        { return nil }
func (c *authSQLConn) Begin() (driver.Tx, error)           { return &authSQLTx{}, nil }
func (c *authSQLConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &authSQLTx{}, nil
}
func (c *authSQLConn) ExecContext(_ context.Context, q string, a []driver.NamedValue) (driver.Result, error) {
	if c.h != nil && c.h.execFn != nil {
		return c.h.execFn(q, a)
	}
	return authRes{n: 1}, nil
}
func (c *authSQLConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &authRows{}, nil
}

type authSQLTx struct{}

func (t *authSQLTx) Commit() error   { return nil }
func (t *authSQLTx) Rollback() error { return nil }

func openAuthMockDB(t *testing.T, h *authSQLHandler) *gorm.DB {
	t.Helper()
	authDrvOnce.Do(func() { sql.Register("auth_repository_mock_pg", &authSQLDriver{}) })
	dsn := t.Name()
	authHMu.Lock()
	authHs[dsn] = h
	authHMu.Unlock()
	t.Cleanup(func() {
		authHMu.Lock()
		delete(authHs, dsn)
		authHMu.Unlock()
	})
	sqlDB, err := sql.Open("auth_repository_mock_pg", dsn)
	if err != nil {
		t.Fatalf("sql.Open: %v", err)
	}
	t.Cleanup(func() { _ = sqlDB.Close() })
	db, err := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger:                 logger.Discard,
		SkipDefaultTransaction: true,
	})
	if err != nil {
		t.Fatalf("gorm.Open: %v", err)
	}
	return db
}

func TestAuthSessionRepository(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	returnRow := true
	db := openAuthMockDB(t, &authSQLHandler{
		queryFn: func(query string, args []driver.NamedValue) (driver.Rows, error) {
			if !returnRow {
				return &authRows{cols: []string{"id"}}, nil
			}
			return &authRows{
				cols: []string{"id", "user_id", "token_hash", "expires_at", "created_at"},
				data: [][]driver.Value{{"ses1", "u1", "hash1", now.Add(time.Hour), now}},
			}, nil
		},
	})
	m := NewAuthSessionRepository(db).WithDB(db)
	if err := m.Insert(&entity.AuthSessionEntity{ID: "ses1", UserID: "u1", TokenHash: "hash1", ExpiresAt: now.Add(time.Hour), CreatedAt: now}); err != nil {
		t.Fatalf("Insert: %v", err)
	}
	s, err := m.SelectActiveByTokenHash("hash1", now)
	if err != nil || s == nil || s.ID != "ses1" {
		t.Fatalf("SelectActiveByTokenHash: %+v %v", s, err)
	}
	s2, err := m.SelectActiveByIDAndUser("ses1", "u1", now)
	if err != nil || s2 == nil || s2.ID != "ses1" {
		t.Fatalf("SelectActiveByIDAndUser: %+v %v", s2, err)
	}
	returnRow = false
	if s, err := m.SelectActiveByTokenHash("missing", now); err != nil || s != nil {
		t.Fatalf("expected nil on not found: %+v %v", s, err)
	}
	if s, err := m.SelectActiveByIDAndUser("missing", "u1", now); err != nil || s != nil {
		t.Fatalf("expected nil on not found: %+v %v", s, err)
	}
	if err := m.ExtendExpiry("ses1", now.Add(2*time.Hour)); err != nil {
		t.Fatalf("ExtendExpiry: %v", err)
	}
	if n, err := m.RevokeAllByUserID("u1", now); err != nil || n != 1 {
		t.Fatalf("RevokeAllByUserID: %d %v", n, err)
	}
	if n, err := m.RevokeOtherSessions("u1", "ses1", now); err != nil || n != 1 {
		t.Fatalf("RevokeOtherSessions: %d %v", n, err)
	}
	if n, err := m.RevokeByTokenHash("hash1", now); err != nil || n != 1 {
		t.Fatalf("RevokeByTokenHash: %d %v", n, err)
	}
}
