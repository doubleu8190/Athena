package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"strings"
	"sync"
	"testing"

	authrepository "athena-golang/src/auth/repository"
	orgrepository "athena-golang/src/org/repository"
	secmodel "athena-golang/src/security/model"
	sprepository "athena-golang/src/systemprompt/repository"
	spmodel "athena-golang/src/systemprompt/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

var (
	spsErrOnce sync.Once
	spsErrMu   sync.Mutex
	spsErrHs   = map[string]func(bool, string) (driver.Rows, error){}
)

type spsErrDrv struct{}

func (d *spsErrDrv) Open(dsn string) (driver.Conn, error) {
	spsErrMu.Lock()
	fn := spsErrHs[dsn]
	spsErrMu.Unlock()
	return &spsErrConn{fn: fn}, nil
}

type spsErrConn struct {
	fn func(isExec bool, q string) (driver.Rows, error)
}

func (c *spsErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *spsErrConn) Close() error                        { return nil }
func (c *spsErrConn) Begin() (driver.Tx, error)           { return &spsTx{}, nil }
func (c *spsErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &spsTx{}, nil
}
func (c *spsErrConn) ExecContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Result, error) {
	if c.fn != nil {
		if _, err := c.fn(true, q); err != nil {
			return nil, err
		}
	}
	return spsRes{n: 1}, nil
}
func (c *spsErrConn) QueryContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Rows, error) {
	if c.fn != nil {
		return c.fn(false, q)
	}
	return &spsRows{}, nil
}

func TestSystemPromptServiceDBErrorsAndEdges(t *testing.T) {
	spsErrOnce.Do(func() { sql.Register("sp_svc_err_pg", &spsErrDrv{}) })
	dbErr := errors.New("db boom")

	spsErrMu.Lock()
	spsErrHs[t.Name()] = func(isExec bool, q string) (driver.Rows, error) {
		return nil, dbErr
	}
	spsErrMu.Unlock()
	t.Cleanup(func() { spsErrMu.Lock(); delete(spsErrHs, t.Name()); spsErrMu.Unlock() })

	sqlDB, _ := sql.Open("sp_svc_err_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := NewSystemPromptService(
		db,
		sprepository.NewSystemPromptVersionRepository(db),
		sprepository.NewSystemPromptSettingRepository(db),
		authrepository.NewAuthSessionRepository(db),
		orgrepository.NewUserRepository(db),
	)

	actor := &secmodel.AuthContext{SessionID: "ses1", User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	member := &secmodel.AuthContext{SessionID: "ses2", User: secmodel.AuthUser{ID: "u1", Role: secmodel.UserRoleMember}}
	txt := "Prompt"
	longTxt := strings.Repeat("a", 200000)

	// Non-admin forbidden
	if _, err := svc.ListVersions(member, "main", 1, 10); err == nil {
		t.Fatal("expected forbidden")
	}
	if _, err := svc.GetVersion(member, "main", "v1"); err == nil {
		t.Fatal("expected forbidden")
	}
	if _, err := svc.Save(member, "main", spmodel.SystemPromptSaveRequest{Content: &txt, ExpectedCurrentVersionID: "v1"}); err == nil {
		t.Fatal("expected forbidden")
	}
	if _, err := svc.Restore(member, "main", spmodel.SystemPromptRestoreRequest{SourceVersionID: "v1", ExpectedCurrentVersionID: "v1"}); err == nil {
		t.Fatal("expected forbidden")
	}

	// Invalid kind & validation
	if _, err := svc.ListVersions(actor, "bad", 1, 10); err == nil {
		t.Fatal("expected invalid kind")
	}
	if _, err := svc.ListVersions(actor, "main", 1, 500); err == nil {
		t.Fatal("expected invalid limit")
	}
	if _, err := svc.GetVersion(actor, "bad", "v1"); err == nil {
		t.Fatal("expected invalid kind")
	}
	if _, err := svc.Save(actor, "bad", spmodel.SystemPromptSaveRequest{Content: &txt, ExpectedCurrentVersionID: "v1"}); err == nil {
		t.Fatal("expected invalid kind")
	}
	if _, err := svc.Save(actor, "main", spmodel.SystemPromptSaveRequest{Content: &longTxt, ExpectedCurrentVersionID: "v1"}); err == nil {
		t.Fatal("expected too long content")
	}
	if _, err := svc.Restore(actor, "bad", spmodel.SystemPromptRestoreRequest{SourceVersionID: "v1", ExpectedCurrentVersionID: "v1"}); err == nil {
		t.Fatal("expected invalid kind")
	}
	if _, err := svc.Restore(actor, "main", spmodel.SystemPromptRestoreRequest{SourceVersionID: "", ExpectedCurrentVersionID: "v1"}); err == nil {
		t.Fatal("expected empty source version")
	}

	// DB errors
	if _, err := svc.GetCurrent(actor, "main"); err == nil {
		t.Fatal("expected db err on GetCurrent")
	}
	if _, err := svc.GetCurrentInternal("main"); err == nil {
		t.Fatal("expected db err on GetCurrentInternal")
	}
	if _, err := svc.ListVersions(actor, "main", 1, 10); err == nil {
		t.Fatal("expected db err on ListVersions")
	}
	if _, err := svc.GetVersion(actor, "main", "v1"); err == nil {
		t.Fatal("expected db err on GetVersion")
	}
	if _, err := svc.Save(actor, "main", spmodel.SystemPromptSaveRequest{Content: &txt, ExpectedCurrentVersionID: "v1"}); err == nil {
		t.Fatal("expected db err on Save")
	}
	if _, err := svc.Restore(actor, "main", spmodel.SystemPromptRestoreRequest{SourceVersionID: "v1", ExpectedCurrentVersionID: "v1"}); err == nil {
		t.Fatal("expected db err on Restore")
	}
}
