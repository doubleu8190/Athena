package service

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

	projrepository "athena-golang/src/project/repository"
	sessrepository "athena-golang/src/session/repository"
	sessmodel "athena-golang/src/session/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type ssRes struct{ n int64 }

func (r ssRes) LastInsertId() (int64, error) { return 0, nil }
func (r ssRes) RowsAffected() (int64, error) { return r.n, nil }

type ssRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *ssRows) Columns() []string { return r.cols }
func (r *ssRows) Close() error      { return nil }
func (r *ssRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type ssH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	ssOnce sync.Once
	ssMu   sync.Mutex
	ssHs   = map[string]*ssH{}
)

type ssDrv struct{}

func (d *ssDrv) Open(dsn string) (driver.Conn, error) {
	ssMu.Lock()
	h := ssHs[dsn]
	ssMu.Unlock()
	return &ssConn{h: h}, nil
}

type ssConn struct{ h *ssH }

func (c *ssConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *ssConn) Close() error                        { return nil }
func (c *ssConn) Begin() (driver.Tx, error)           { return &ssTx{}, nil }
func (c *ssConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &ssTx{}, nil
}
func (c *ssConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return ssRes{n: 1}, nil
}
func (c *ssConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &ssRows{}, nil
}

type ssTx struct{}

func (t *ssTx) Commit() error   { return nil }
func (t *ssTx) Rollback() error { return nil }

func TestSessionService(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	sessFound := true
	projFound := true
	activeRuns := int64(0)

	ssOnce.Do(func() { sql.Register("sess_svc_mock_pg", &ssDrv{}) })
	ssMu.Lock()
	ssHs[t.Name()] = &ssH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "from runs"):
				return &ssRows{cols: []string{"count"}, data: [][]driver.Value{{activeRuns}}}, nil
			case strings.Contains(ql, "count(*)"):
				return &ssRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, `from "projects"`):
				if !projFound {
					return &ssRows{cols: []string{"id"}}, nil
				}
				return &ssRows{cols: []string{"id", "owner_id", "name", "created_at", "updated_at"}, data: [][]driver.Value{{"p1", "u1", "P1", now, now}}}, nil
			default:
				if !sessFound {
					return &ssRows{cols: []string{"id"}}, nil
				}
				return &ssRows{
					cols: []string{"id", "owner_id", "title", "project_id", "last_message_sequence", "created_at", "updated_at"},
					data: [][]driver.Value{{"s1", "u1", "OldTitle", nil, int64(0), now, now}},
				}, nil
			}
		},
	}
	ssMu.Unlock()
	t.Cleanup(func() { ssMu.Lock(); delete(ssHs, t.Name()); ssMu.Unlock() })

	sqlDB, _ := sql.Open("sess_svc_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := NewSessionService(db, sessrepository.NewSessionRepository(db), projrepository.NewProjectRepository(db))

	title, pid := "Chat 1", "p1"
	badCtrl := "bad\x00"
	if _, err := svc.Create("u1", &sessmodel.SessionCreateRequest{Title: &badCtrl}); err == nil {
		t.Fatalf("expected title invalid")
	}
	if created, err := svc.Create("u1", &sessmodel.SessionCreateRequest{Title: &title, ProjectID: &pid}); err != nil || created.ID == "" {
		t.Fatalf("Create failed: %+v %v", created, err)
	}
	if got, err := svc.Get("u1", "s1"); err != nil || got.ID != "s1" {
		t.Fatalf("Get failed: %+v %v", got, err)
	}
	if _, err := svc.Get("u1", ""); err == nil {
		t.Fatalf("expected not found for empty id")
	}
	if _, err := svc.List("u1", 0, 10, "", false, ""); err == nil {
		t.Fatalf("expected invalid pagination")
	}
	if _, err := svc.List("u1", 1, 10, "p1", true, ""); err == nil {
		t.Fatalf("expected invalid filter")
	}
	if _, err := svc.List("u1", 1, 10, "", false, strings.Repeat("a", 200)); err == nil {
		t.Fatalf("expected query too long")
	}
	if list, err := svc.List("u1", 1, 10, "p1", false, "hi"); err != nil || len(list.Items) != 1 {
		t.Fatalf("List failed: %+v %v", list, err)
	}

	// Update: no-op, active run conflict, title+project change
	if _, err := svc.Update("u1", "s1", nil); err == nil {
		t.Fatalf("expected invalid update")
	}
	sameTitle := "OldTitle"
	if res, err := svc.Update("u1", "s1", &sessmodel.SessionUpdateRequest{HasTitle: true, Title: &sameTitle}); err != nil || *res.Title != "OldTitle" {
		t.Fatalf("no-op update failed: %+v %v", res, err)
	}
	activeRuns = 1
	if _, err := svc.Update("u1", "s1", &sessmodel.SessionUpdateRequest{HasProjectID: true, ProjectID: &pid}); err == nil {
		t.Fatalf("expected active run conflict")
	}
	if err := svc.Delete("u1", "s1"); err == nil {
		t.Fatalf("expected active run conflict on delete")
	}
	activeRuns = 0
	newTitle := "NewTitle"
	if res, err := svc.Update("u1", "s1", &sessmodel.SessionUpdateRequest{HasTitle: true, Title: &newTitle, HasProjectID: true, ProjectID: &pid}); err != nil || *res.Title != "NewTitle" {
		t.Fatalf("update failed: %+v %v", res, err)
	}
	if err := svc.Delete("u1", "s1"); err != nil {
		t.Fatalf("Delete failed: %v", err)
	}

	// Not found branches
	projFound = false
	if _, err := svc.Create("u1", &sessmodel.SessionCreateRequest{ProjectID: &pid}); err == nil {
		t.Fatalf("expected project_not_found")
	}
	sessFound = false
	if _, err := svc.Get("u1", "s1"); err == nil {
		t.Fatalf("expected session_not_found")
	}
	if err := svc.Delete("u1", "s1"); err == nil {
		t.Fatalf("expected session_not_found on delete")
	}
}
