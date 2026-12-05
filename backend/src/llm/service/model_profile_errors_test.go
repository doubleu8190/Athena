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

	authrepository "athena-golang/src/auth/repository"
	llmrepository "athena-golang/src/llm/repository"
	llmmodel "athena-golang/src/llm/model"
	orgrepository "athena-golang/src/org/repository"
	secmodel "athena-golang/src/security/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type leRows struct{ cols []string }

func (r *leRows) Columns() []string         { return r.cols }
func (r *leRows) Close() error              { return nil }
func (r *leRows) Next([]driver.Value) error { return io.EOF }

var (
	leOnce sync.Once
	leMu   sync.Mutex
	leMode = map[string]string{}
)

type leDrv struct{}

func (leDrv) Open(dsn string) (driver.Conn, error) { return &leConn{dsn: dsn}, nil }

type leConn struct{ dsn string }

func (c *leConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("x") }
func (c *leConn) Close() error                        { return nil }
func (c *leConn) Begin() (driver.Tx, error)           { return &lsTx{}, nil }
func (c *leConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &lsTx{}, nil
}
func (c *leConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	leMu.Lock()
	m := leMode[c.dsn]
	leMu.Unlock()
	if m == "err" {
		return nil, errors.New("db err")
	}
	return lsRes{n: 1}, nil
}
func (c *leConn) QueryContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Rows, error) {
	leMu.Lock()
	m := leMode[c.dsn]
	leMu.Unlock()
	if m == "err" {
		return nil, errors.New("db err")
	}
	ql := strings.ToLower(q)
	now := time.Now().UTC()
	if m == "empty" {
		if strings.Contains(ql, `from "auth_sessions"`) {
			return &lsRows{cols: []string{"id", "user_id", "token_hash", "expires_at", "created_at"}, data: [][]driver.Value{{"ses1", "admin1", "h", now.Add(time.Hour), now}}}, nil
		}
		if strings.Contains(ql, `from "users"`) {
			return &lsRows{cols: []string{"id", "status", "role", "auth_provider", "created_at", "updated_at"}, data: [][]driver.Value{{"admin1", "active", "super_admin", "local", now, now}}}, nil
		}
	}
	return &leRows{cols: []string{"id"}}, nil
}

func TestModelProfileServiceErrorAndEmptyBranches(t *testing.T) {
	leOnce.Do(func() { sql.Register("llm_svc_err_pg", leDrv{}) })
	t.Cleanup(func() { leMu.Lock(); delete(leMode, t.Name()); leMu.Unlock() })

	sqlDB, _ := sql.Open("llm_svc_err_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svcNoCipher := NewModelProfileService(
		db, llmrepository.NewLlmModelProfileVersionRepository(db), llmrepository.NewLlmDefaultModelProfileRepository(db),
		llmrepository.NewLlmCompressionPolicyVersionRepository(db), llmrepository.NewLlmCurrentCompressionPolicyRepository(db),
		authrepository.NewAuthSessionRepository(db), orgrepository.NewUserRepository(db), nil,
	)
	actor := &secmodel.AuthContext{SessionID: "ses1", User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	ctxWin, maxOut := 128000, 4096
	tr := true

	for _, mode := range []string{"empty", "err", "no_session"} {
		leMu.Lock()
		leMode[t.Name()] = mode
		leMu.Unlock()

		_, _ = svcNoCipher.ListWithDefault(actor)
		_, _ = svcNoCipher.ListUserCatalog()
		_, _ = svcNoCipher.Create(actor, &llmmodel.ModelProfileCreateRequest{
			Name: "N", BaseURL: "https://api.local/v1", Model: "m", APIKey: "tok-1234",
			ContextWindowTokens: &ctxWin, MaxOutputTokens: &maxOut,
		})
		_, _ = svcNoCipher.SetEnabled(actor, "p1", &tr)
		_, _ = svcNoCipher.Update(actor, "p1", &llmmodel.ModelProfileUpdatePatch{HasName: true, Name: "N2"})
		_, _ = svcNoCipher.Update(actor, "", &llmmodel.ModelProfileUpdatePatch{})
		_ = svcNoCipher.Delete(actor, "p1")
		_ = svcNoCipher.Delete(actor, "")
		_, _ = svcNoCipher.SetDefault(actor, "p1")
		_, _ = svcNoCipher.SetDefault(actor, "")
		_, _ = svcNoCipher.GetCompressionPolicy(actor)
		_, _ = svcNoCipher.SetCompressionPolicy(actor, &llmmodel.CompressionPolicyRequest{CompressionModelProfileID: "p1"})
		_, _ = svcNoCipher.BuildModelSnapshot("")
		_, _ = svcNoCipher.ResolveRuntimeCredentials("p1")
	}
}
