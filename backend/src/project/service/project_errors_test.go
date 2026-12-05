package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"strings"
	"sync"
	"testing"

	projrepository "athena-golang/src/project/repository"
	projmodel "athena-golang/src/project/model"
	sessrepository "athena-golang/src/session/repository"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

var (
	psErrOnce sync.Once
	psErrMu   sync.Mutex
	psErrHs   = map[string]func(bool, string) (driver.Rows, error){}
)

type psErrDrv struct{}

func (d *psErrDrv) Open(dsn string) (driver.Conn, error) {
	psErrMu.Lock()
	fn := psErrHs[dsn]
	psErrMu.Unlock()
	return &psErrConn{fn: fn}, nil
}

type psErrConn struct {
	fn func(isExec bool, q string) (driver.Rows, error)
}

func (c *psErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *psErrConn) Close() error                        { return nil }
func (c *psErrConn) Begin() (driver.Tx, error)           { return &psTx{}, nil }
func (c *psErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &psTx{}, nil
}
func (c *psErrConn) ExecContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Result, error) {
	if c.fn != nil {
		if _, err := c.fn(true, q); err != nil {
			return nil, err
		}
	}
	return psRes{n: 1}, nil
}
func (c *psErrConn) QueryContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Rows, error) {
	if c.fn != nil {
		return c.fn(false, q)
	}
	return &psRows{}, nil
}

func TestProjectServiceDBErrorsAndEdges(t *testing.T) {
	psErrOnce.Do(func() { sql.Register("proj_svc_err_pg", &psErrDrv{}) })
	dbErr := errors.New("db boom")
	failMode := "all"

	psErrMu.Lock()
	psErrHs[t.Name()] = func(isExec bool, q string) (driver.Rows, error) {
		switch failMode {
		case "all":
			return nil, dbErr
		case "exec":
			if isExec {
				return nil, dbErr
			}
			return &psRows{cols: []string{"id"}}, nil
		default:
			return &psRows{cols: []string{"id"}}, nil
		}
	}
	psErrMu.Unlock()
	t.Cleanup(func() { psErrMu.Lock(); delete(psErrHs, t.Name()); psErrMu.Unlock() })

	sqlDB, _ := sql.Open("proj_svc_err_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := NewProjectService(db, projrepository.NewProjectRepository(db), sessrepository.NewSessionRepository(db))

	name := "Valid"
	longName := strings.Repeat("a", 300)
	longDesc := strings.Repeat("a", 5000)
	longInst := strings.Repeat("a", 30000)
	emptyName := "   "

	// Validation edges
	if _, err := svc.Create("u1", &projmodel.ProjectCreateRequest{Name: &emptyName}); err == nil {
		t.Fatal("expected empty name err")
	}
	if _, err := svc.Create("u1", &projmodel.ProjectCreateRequest{Name: &longName}); err == nil {
		t.Fatal("expected long name err")
	}
	if _, err := svc.Create("u1", &projmodel.ProjectCreateRequest{Name: &name, Description: &longDesc}); err == nil {
		t.Fatal("expected long desc err")
	}
	if _, err := svc.Create("u1", &projmodel.ProjectCreateRequest{Name: &name, Instructions: &longInst}); err == nil {
		t.Fatal("expected long inst err")
	}
	if _, err := svc.Get("u1", ""); err == nil {
		t.Fatal("expected not found for empty id")
	}
	if _, err := svc.List("u1", 1, 500); err == nil {
		t.Fatal("expected invalid limit")
	}

	// DB error propagation
	if _, err := svc.Create("u1", &projmodel.ProjectCreateRequest{Name: &name}); err == nil {
		t.Fatal("expected db err on Create")
	}
	if _, err := svc.Get("u1", "p1"); err == nil {
		t.Fatal("expected db err on Get")
	}
	if _, err := svc.List("u1", 1, 10); err == nil {
		t.Fatal("expected db err on List")
	}
	if _, err := svc.Update("u1", "p1", &projmodel.ProjectUpdateRequest{HasName: true, Name: &name}); err == nil {
		t.Fatal("expected db err on Update")
	}
	if err := svc.Delete("u1", "p1", false); err == nil {
		t.Fatal("expected db err on Delete")
	}

	// Not found on Update
	failMode = "empty"
	if _, err := svc.Update("u1", "p1", &projmodel.ProjectUpdateRequest{HasName: true, Name: &name}); err == nil {
		t.Fatal("expected not found on Update")
	}
}
