package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"strings"
	"sync"
	"testing"

	orgrepository "athena-golang/src/org/repository"
	prefrepository "athena-golang/src/preference/repository"
	prefmodel "athena-golang/src/preference/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

var (
	prsErrOnce sync.Once
	prsErrMu   sync.Mutex
	prsErrHs   = map[string]func(bool, string) (driver.Rows, error){}
)

type prsErrDrv struct{}

func (d *prsErrDrv) Open(dsn string) (driver.Conn, error) {
	prsErrMu.Lock()
	fn := prsErrHs[dsn]
	prsErrMu.Unlock()
	return &prsErrConn{fn: fn}, nil
}

type prsErrConn struct {
	fn func(isExec bool, q string) (driver.Rows, error)
}

func (c *prsErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *prsErrConn) Close() error                        { return nil }
func (c *prsErrConn) Begin() (driver.Tx, error)           { return &prsTx{}, nil }
func (c *prsErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &prsTx{}, nil
}
func (c *prsErrConn) ExecContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Result, error) {
	if c.fn != nil {
		if _, err := c.fn(true, q); err != nil {
			return nil, err
		}
	}
	return prsRes{n: 1}, nil
}
func (c *prsErrConn) QueryContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Rows, error) {
	if c.fn != nil {
		return c.fn(false, q)
	}
	return &prsRows{}, nil
}

func TestPreferenceServiceDBErrorsAndEdges(t *testing.T) {
	prsErrOnce.Do(func() { sql.Register("pref_svc_err_pg", &prsErrDrv{}) })
	dbErr := errors.New("db boom")
	mode := "err"

	prsErrMu.Lock()
	prsErrHs[t.Name()] = func(isExec bool, q string) (driver.Rows, error) {
		if mode == "err" {
			return nil, dbErr
		}
		return &prsRows{cols: []string{"id"}}, nil
	}
	prsErrMu.Unlock()
	t.Cleanup(func() { prsErrMu.Lock(); delete(prsErrHs, t.Name()); prsErrMu.Unlock() })

	sqlDB, _ := sql.Open("pref_svc_err_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := NewPreferenceService(db, prefrepository.NewUserWorkProfileRepository(db), prefrepository.NewUserMemoryRepository(db), orgrepository.NewUserRepository(db))

	tr := true
	inst := "ok"
	badCtrl := "bad\x00"
	longInst := strings.Repeat("a", 10000)
	empty := "   "
	mem := "fact"
	longMem := strings.Repeat("a", 2000)

	// Validation edges
	if _, err := svc.UpdatePreferences("u1", &badCtrl, &tr); err == nil {
		t.Fatal("expected ctrl err")
	}
	if _, err := svc.UpdatePreferences("u1", &longInst, &tr); err == nil {
		t.Fatal("expected long inst err")
	}
	if _, err := svc.CreateMemory("u1", nil, prefmodel.UserMemorySourceManual); err == nil {
		t.Fatal("expected nil content err")
	}
	if _, err := svc.CreateMemory("u1", &empty, prefmodel.UserMemorySourceManual); err == nil {
		t.Fatal("expected empty content err")
	}
	if _, err := svc.CreateMemory("u1", &badCtrl, prefmodel.UserMemorySourceManual); err == nil {
		t.Fatal("expected ctrl content err")
	}
	if _, err := svc.CreateMemory("u1", &longMem, prefmodel.UserMemorySourceManual); err == nil {
		t.Fatal("expected long content err")
	}
	if _, err := svc.UpdateMemory("u1", "m1", nil); err == nil {
		t.Fatal("expected nil update content err")
	}
	if _, err := svc.UpdateMemory("u1", "m1", &empty); err == nil {
		t.Fatal("expected empty update content err")
	}

	// DB errors
	if _, err := svc.GetPreferences("u1"); err == nil {
		t.Fatal("expected db err on GetPreferences")
	}
	if _, err := svc.UpdatePreferences("u1", &inst, &tr); err == nil {
		t.Fatal("expected db err on UpdatePreferences")
	}
	if _, err := svc.ListMemories("u1"); err == nil {
		t.Fatal("expected db err on ListMemories")
	}
	if _, err := svc.CreateMemory("u1", &mem, prefmodel.UserMemorySourceManual); err == nil {
		t.Fatal("expected db err on CreateMemory")
	}
	if _, err := svc.UpdateMemory("u1", "m1", &mem); err == nil {
		t.Fatal("expected db err on UpdateMemory")
	}
	if err := svc.DeleteMemory("u1", "m1"); err == nil {
		t.Fatal("expected db err on DeleteMemory")
	}
	if _, err := svc.GetPreferenceContext("u1"); err == nil {
		t.Fatal("expected db err on GetPreferenceContext")
	}
	if _, err := svc.BuildPreferencePromptContext("u1"); err == nil {
		t.Fatal("expected db err on BuildPreferencePromptContext")
	}

	// Empty preference context returns ""
	mode = "empty"
	if got, err := svc.BuildPreferencePromptContext("u1"); err != nil || got != "" {
		t.Fatalf("expected empty prompt context, got %q %v", got, err)
	}
}
