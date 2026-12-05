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

	"athena-golang/src/file/entity"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type fmRes struct{ n int64 }

func (r fmRes) LastInsertId() (int64, error) { return 0, nil }
func (r fmRes) RowsAffected() (int64, error) { return r.n, nil }

type fmRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *fmRows) Columns() []string { return r.cols }
func (r *fmRows) Close() error      { return nil }
func (r *fmRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type fmH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	fmOnce sync.Once
	fmMu   sync.Mutex
	fmHs   = map[string]*fmH{}
)

type fmDrv struct{}

func (d *fmDrv) Open(dsn string) (driver.Conn, error) {
	fmMu.Lock()
	h := fmHs[dsn]
	fmMu.Unlock()
	return &fmConn{h: h}, nil
}

type fmConn struct{ h *fmH }

func (c *fmConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *fmConn) Close() error                        { return nil }
func (c *fmConn) Begin() (driver.Tx, error)           { return &fmTx{}, nil }
func (c *fmConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &fmTx{}, nil
}
func (c *fmConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return fmRes{n: 1}, nil
}
func (c *fmConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &fmRows{}, nil
}

type fmTx struct{}

func (t *fmTx) Commit() error   { return nil }
func (t *fmTx) Rollback() error { return nil }

func TestSessionFileRepository(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	found := true
	fmOnce.Do(func() { sql.Register("file_repository_mock_pg", &fmDrv{}) })
	fmMu.Lock()
	fmHs[t.Name()] = &fmH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			if strings.Contains(ql, "count(*)") {
				return &fmRows{cols: []string{"count"}, data: [][]driver.Value{{int64(3)}}}, nil
			}
			if strings.Contains(ql, "union") {
				return &fmRows{cols: []string{"key"}, data: [][]driver.Value{{"session-files/ab/f1"}}}, nil
			}
			if !found {
				return &fmRows{cols: []string{"id"}}, nil
			}
			return &fmRows{
				cols: []string{"id", "session_id", "owner_id", "source", "filename", "mime_type", "size_bytes", "sha256", "object_key", "extraction_status", "created_at"},
				data: [][]driver.Value{{"f1", "s1", "u1", "upload", "a.txt", "text/plain", int64(5), "h", "session-files/ab/f1", "none", now}},
			}, nil
		},
	}
	fmMu.Unlock()
	t.Cleanup(func() { fmMu.Lock(); delete(fmHs, t.Name()); fmMu.Unlock() })
	sqlDB, _ := sql.Open("file_repository_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	m := NewSessionFileRepository(db).WithDB(db)
	_ = m.Insert(&entity.SessionFileEntity{ID: "f1", SessionID: "s1", OwnerID: "u1", CreatedAt: now})
	_ = m.UpdateByID(&entity.SessionFileEntity{ID: "f1", SessionID: "s1", OwnerID: "u1", CreatedAt: now})
	if r, err := m.FindUploadRequest("s1", "u1", "ik1"); err != nil || r == nil {
		t.Fatalf("FindUploadRequest: %v", err)
	}
	if r, err := m.FindByArtifactOrigin("c1", 0); err != nil || r == nil {
		t.Fatalf("FindByArtifactOrigin: %v", err)
	}
	if c, err := m.CountBySessionID("s1"); err != nil || c != 3 {
		t.Fatalf("CountBySessionID: %d %v", c, err)
	}
	if r, err := m.GetByIDAndSessionAndOwner("f1", "s1", "u1"); err != nil || r == nil {
		t.Fatalf("GetByIDAndSessionAndOwner: %v", err)
	}
	if r, err := m.GetVisible("s1", "u1", "f1"); err != nil || r == nil {
		t.Fatalf("GetVisible: %v", err)
	}
	if rows, err := m.ListVisible("s1", "u1", &now, "f0", 10); err != nil || len(rows) != 1 {
		t.Fatalf("ListVisible: %v", err)
	}
	if rows, err := m.ListBySessionID("s1"); err != nil || len(rows) != 1 {
		t.Fatalf("ListBySessionID: %v", err)
	}
	if refs, err := m.FindReferencedObjectKeys(nil); err != nil || refs != nil {
		t.Fatalf("FindReferencedObjectKeys nil")
	}
	if refs, err := m.FindReferencedObjectKeys([]string{"session-files/ab/f1"}); err != nil || len(refs) != 1 {
		t.Fatalf("FindReferencedObjectKeys: %v %v", refs, err)
	}

	found = false
	if r, err := m.FindUploadRequest("s1", "u1", "x"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := m.FindByArtifactOrigin("x", 0); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := m.GetByIDAndSessionAndOwner("x", "s1", "u1"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := m.GetVisible("s1", "u1", "x"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
}
