package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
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

var (
	ssErrOnce sync.Once
	ssErrMu   sync.Mutex
	ssErrHs   = map[string]func(bool, string) (driver.Rows, error){}
)

type ssErrDrv struct{}

func (d *ssErrDrv) Open(dsn string) (driver.Conn, error) {
	ssErrMu.Lock()
	fn := ssErrHs[dsn]
	ssErrMu.Unlock()
	return &ssErrConn{fn: fn}, nil
}

type ssErrConn struct {
	fn func(isExec bool, q string) (driver.Rows, error)
}

func (c *ssErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *ssErrConn) Close() error                        { return nil }
func (c *ssErrConn) Begin() (driver.Tx, error)           { return &ssTx{}, nil }
func (c *ssErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &ssTx{}, nil
}
func (c *ssErrConn) ExecContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Result, error) {
	if c.fn != nil {
		if _, err := c.fn(true, q); err != nil {
			return nil, err
		}
	}
	return ssRes{n: 1}, nil
}
func (c *ssErrConn) QueryContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Rows, error) {
	if c.fn != nil {
		return c.fn(false, q)
	}
	return &ssRows{}, nil
}

func TestSessionServiceDBErrorsAndEdges(t *testing.T) {
	ssErrOnce.Do(func() { sql.Register("sess_svc_err_pg", &ssErrDrv{}) })
	dbErr := errors.New("db boom")
	now := time.Now().UTC().Truncate(time.Second)
	mode := "err"

	ssErrMu.Lock()
	ssErrHs[t.Name()] = func(isExec bool, q string) (driver.Rows, error) {
		if mode == "err" {
			return nil, dbErr
		}
		ql := strings.ToLower(q)
		if mode == "sess_no_proj" {
			if strings.Contains(ql, `from "projects"`) {
				return &ssRows{cols: []string{"id"}}, nil
			}
			if strings.Contains(ql, "count(*)") {
				return &ssRows{cols: []string{"count"}, data: [][]driver.Value{{int64(0)}}}, nil
			}
			return &ssRows{
				cols: []string{"id", "owner_id", "title", "project_id", "last_message_sequence", "created_at", "updated_at"},
				data: [][]driver.Value{{"s1", "u1", "Old", "p1", int64(0), now, now}},
			}, nil
		}
		return &ssRows{cols: []string{"id"}}, nil
	}
	ssErrMu.Unlock()
	t.Cleanup(func() { ssErrMu.Lock(); delete(ssErrHs, t.Name()); ssErrMu.Unlock() })

	sqlDB, _ := sql.Open("sess_svc_err_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := NewSessionService(db, sessrepository.NewSessionRepository(db), projrepository.NewProjectRepository(db))

	title := "Chat"
	longTitle := strings.Repeat("a", 300)
	pid := "p2"

	// Validation edges
	if _, err := svc.Create("u1", &sessmodel.SessionCreateRequest{Title: &longTitle}); err == nil {
		t.Fatal("expected long title err")
	}
	if _, err := svc.List("u1", 1, 500, "", false, ""); err == nil {
		t.Fatal("expected invalid limit")
	}

	// DB errors
	if _, err := svc.Create("u1", &sessmodel.SessionCreateRequest{Title: &title}); err == nil {
		t.Fatal("expected db err on Create")
	}
	if _, err := svc.Create("u1", nil); err == nil {
		t.Fatal("expected db err on Create nil req")
	}
	if _, err := svc.Get("u1", "s1"); err == nil {
		t.Fatal("expected db err on Get")
	}
	if _, err := svc.List("u1", 1, 10, "", true, ""); err == nil {
		t.Fatal("expected db err on List unassigned")
	}
	if _, err := svc.Update("u1", "s1", &sessmodel.SessionUpdateRequest{HasTitle: true, Title: &title}); err == nil {
		t.Fatal("expected db err on Update")
	}
	if err := svc.Delete("u1", "s1"); err == nil {
		t.Fatal("expected db err on Delete")
	}

	// Update: detach project (ProjectID=nil) & project not found
	mode = "sess_no_proj"
	if res, err := svc.Update("u1", "s1", &sessmodel.SessionUpdateRequest{HasProjectID: true, ProjectID: nil}); err != nil || res.ProjectID != nil {
		t.Fatalf("expected detach project ok, got %+v %v", res, err)
	}
	if _, err := svc.Update("u1", "s1", &sessmodel.SessionUpdateRequest{HasProjectID: true, ProjectID: &pid}); err == nil {
		t.Fatal("expected project_not_found on Update")
	}
	if _, err := svc.Update("u1", "s1", &sessmodel.SessionUpdateRequest{HasTitle: true, Title: &longTitle}); err == nil {
		t.Fatal("expected long title err on Update")
	}

	// Update not found
	mode = "empty"
	if _, err := svc.Update("u1", "s1", &sessmodel.SessionUpdateRequest{HasTitle: true, Title: &title}); err == nil {
		t.Fatal("expected not found on Update")
	}
}
