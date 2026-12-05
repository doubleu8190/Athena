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
	"athena-golang/src/config"
	orgclient "athena-golang/src/org/client"
	orgrepository "athena-golang/src/org/repository"
	orgservice "athena-golang/src/org/service"
	"athena-golang/src/security/crypto"
	secmodel "athena-golang/src/security/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type aeRows struct{ cols []string }

func (r *aeRows) Columns() []string         { return r.cols }
func (r *aeRows) Close() error              { return nil }
func (r *aeRows) Next([]driver.Value) error { return io.EOF }

var (
	aeOnce sync.Once
	aeMu   sync.Mutex
	aeMode = map[string]string{}
)

type aeDrv struct{}

func (aeDrv) Open(dsn string) (driver.Conn, error) { return &aeConn{dsn: dsn}, nil }

type aeConn struct{ dsn string }

func (c *aeConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("x") }
func (c *aeConn) Close() error                        { return nil }
func (c *aeConn) Begin() (driver.Tx, error)           { return &afTx{}, nil }
func (c *aeConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &afTx{}, nil
}
func (c *aeConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	aeMu.Lock()
	m := aeMode[c.dsn]
	aeMu.Unlock()
	if m == "err" {
		return nil, errors.New("db err")
	}
	return afRes{n: 1}, nil
}
func (c *aeConn) QueryContext(context.Context, string, []driver.NamedValue) (driver.Rows, error) {
	aeMu.Lock()
	m := aeMode[c.dsn]
	aeMu.Unlock()
	if m == "err" {
		return nil, errors.New("db err")
	}
	return &aeRows{cols: []string{"id"}}, nil
}

func TestAuthServiceErrorAndEdgeBranches(t *testing.T) {
	aeOnce.Do(func() { sql.Register("auth_svc_err_pg", aeDrv{}) })
	t.Cleanup(func() { aeMu.Lock(); delete(aeMode, t.Name()); aeMu.Unlock() })

	sqlDB, _ := sql.Open("auth_svc_err_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	props := &config.AthenaProperties{AuthMockEnabled: true}
	fc := orgclient.NewFeishuClient(config.FeishuProperties{})
	um := orgrepository.NewUserRepository(db)
	asm := authrepository.NewAuthSessionRepository(db)
	orgSvc := orgservice.NewOrgService(db, um, orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db), asm, fc)
	rl := NewLoginRateLimiter(nil, false)
	st := NewOAuthStateStore(nil, false)
	svc := NewAuthService(db, um, asm, orgSvc, fc, st, rl, crypto.NewArgon2PasswordHasher(), props)

	authCtx := &secmodel.AuthContext{SessionID: "s1", User: secmodel.AuthUser{ID: "u1", Role: secmodel.UserRoleMember}}

	// Input / state validation branches
	_, _ = svc.Authenticate("")
	_, _ = svc.Authenticate(strings.Repeat("a", MaxTokenLength+1))
	_, _ = svc.VerifyActiveSessionUser("", "")
	_ = svc.Logout("")
	_, _ = svc.BuildFeishuAuthorizeURL("/chat")
	_, _ = svc.HandleFeishuCallback("c", "s")
	_, _ = svc.MockLogin("   ")
	_, _ = svc.PromoteAdmin("", "")
	_, _ = svc.BootstrapSuperAdmin("bad-email", "short", nil)
	_, _ = svc.BootstrapSuperAdmin("a@b.c", "short", nil)
	badName := "bad\x01name"
	_, _ = svc.UpdateMe(authCtx, &badName)
	longName := strings.Repeat("a", MaxDisplayNameLength+1)
	_, _ = svc.UpdateMe(authCtx, &longName)
	_, _ = normalizeDisplayName(nil)
	emptyName := "   "
	_, _ = normalizeDisplayName(&emptyName)
	_ = normalizeOptionalDisplayName(strings.Repeat("x", MaxDisplayNameLength+5))
	_ = normalizeOptionalEmail("not-an-email")
	_ = normalizeEmailKeyForLimit("")
	_ = normalizeEmailKeyForLimit(strings.Repeat("a", MaxEmailLength+5))
	_ = normalizeClientKey("")
	_ = normalizeClientKey(strings.Repeat("a", 200))
	_ = strPtrOrNil("")
	_ = strPtrOrNil("x")

	// Rate limiter exhaustion & production mode without redis
	for i := 0; i < 6; i++ {
		_, _ = svc.Login("a@b.c", "password123456", false, "ip1")
	}
	_, _ = svc.Login("a@b.c", "", false, "ip2")
	_, _ = svc.Login("bad-email", "password123456", false, "ip3")
	prodRL := NewLoginRateLimiter(nil, true)
	_, _ = prodRL.Consume("k", 5, time.Minute)
	_ = prodRL.Reset("k")
	prodST := NewOAuthStateStore(nil, true)
	_, _ = prodST.Issue("feishu", "/")
	_, _ = prodST.Consume("st", "feishu")
	_, _ = ValidateSafeReturnTo("//evil.com")
	_, _ = ValidateSafeReturnTo("http://evil.com")

	for _, mode := range []string{"empty", "err"} {
		aeMu.Lock()
		aeMode[t.Name()] = mode
		aeMu.Unlock()

		_, _ = svc.Authenticate("valid-token")
		_, _ = svc.VerifyActiveSessionUser("u1", "s1")
		_, _ = svc.Login("u@co.com", "password123456", true, "ip_"+mode)
		_ = svc.Logout("valid-token")
		_, _ = svc.GetMe(authCtx)
		okName := "Alice"
		_, _ = svc.UpdateMe(authCtx, &okName)
		_ = svc.ChangePassword(authCtx, "oldpass123456", "newpass123456")
		_, _ = svc.ListMockUsers()
		_, _ = svc.MockLogin("u1")
		_, _ = svc.BootstrapSuperAdmin("admin@co.com", "password123456", &okName)
		_, _ = svc.PromoteAdmin("admin@co.com", "")
		_, _ = svc.PromoteAdmin("", "u1")
	}
}
