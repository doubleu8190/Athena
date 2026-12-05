package controller

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"

	authrepository "athena-golang/src/auth/repository"
	authservice "athena-golang/src/auth/service"
	"athena-golang/src/config"
	orgclient "athena-golang/src/org/client"
	orgrepository "athena-golang/src/org/repository"
	orgservice "athena-golang/src/org/service"
	"athena-golang/src/security/crypto"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

var authErrOnce sync.Once

type authErrDrv struct{}

func (authErrDrv) Open(string) (driver.Conn, error) { return authErrConn{}, nil }

type authErrConn struct{}

func (authErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("x") }
func (authErrConn) Close() error                        { return nil }
func (authErrConn) Begin() (driver.Tx, error)           { return nil, errors.New("db err") }
func (authErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return nil, errors.New("db err")
}
func (authErrConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return nil, errors.New("db err")
}
func (authErrConn) QueryContext(context.Context, string, []driver.NamedValue) (driver.Rows, error) {
	return nil, errors.New("db err")
}

func TestAuthControllerErrorBranches(t *testing.T) {
	gin.SetMode(gin.TestMode)
	authErrOnce.Do(func() { sql.Register("auth_ctl_err_pg", authErrDrv{}) })
	sqlDB, _ := sql.Open("auth_ctl_err_pg", "dsn")
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	props := &config.AthenaProperties{AuthMockEnabled: true}
	fc := orgclient.NewFeishuClient(config.FeishuProperties{})
	um := orgrepository.NewUserRepository(db)
	asm := authrepository.NewAuthSessionRepository(db)
	orgSvc := orgservice.NewOrgService(db, um, orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db), asm, fc)
	authSvc := authservice.NewAuthService(db, um, asm, orgSvc, fc, authservice.NewOAuthStateStore(nil, false), authservice.NewLoginRateLimiter(nil, false), crypto.NewArgon2PasswordHasher(), props)
	ctl := NewAuthController(authSvc, orgSvc, props)

	withAuth := false
	r := gin.New()
	r.Use(func(c *gin.Context) {
		if withAuth {
			c.Set(filter.PreAuthContextAttr, &secmodel.AuthContext{SessionID: "s1", User: secmodel.AuthUser{ID: "u1", Role: secmodel.UserRoleMember}})
		}
		c.Next()
	})
	ctl.RegisterRoutes(r)

	// Unauthenticated protected endpoints
	for _, tc := range []struct{ method, path string }{
		{http.MethodGet, "/api/v1/auth/me"},
		{http.MethodPatch, "/api/v1/auth/me"},
		{http.MethodPost, "/api/v1/auth/password"},
	} {
		req := httptest.NewRequest(tc.method, tc.path, nil)
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		if w.Code != http.StatusUnauthorized {
			t.Fatalf("%s %s expected 401, got %d", tc.method, tc.path, w.Code)
		}
	}

	// Bad JSON & service error branches
	withAuth = true
	for _, tc := range []struct{ method, path, body string }{
		{http.MethodPost, "/api/v1/auth/login", "{bad"},
		{http.MethodPost, "/api/v1/auth/login", `{"email":"a@b.c","password":"secretpassword"}`},
		{http.MethodGet, "/api/v1/auth/feishu/authorize", ""},
		{http.MethodGet, "/api/v1/auth/feishu/callback", ""},
		{http.MethodGet, "/api/v1/auth/me", ""},
		{http.MethodPatch, "/api/v1/auth/me", "{bad"},
		{http.MethodPatch, "/api/v1/auth/me", `{"display_name":"Alice"}`},
		{http.MethodPost, "/api/v1/auth/password", "{bad"},
		{http.MethodPost, "/api/v1/auth/password", `{"current_password":"a","new_password":"b"}`},
		{http.MethodGet, "/api/v1/auth/mock/users", ""},
		{http.MethodPost, "/api/v1/auth/mock/login", "{bad"},
		{http.MethodPost, "/api/v1/auth/mock/login", `{"user_id":"u1"}`},
	} {
		req := httptest.NewRequest(tc.method, tc.path, strings.NewReader(tc.body))
		if tc.body != "" {
			req.Header.Set("Content-Type", "application/json")
		}
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		if w.Code < 400 {
			t.Fatalf("%s %s expected error, got %d", tc.method, tc.path, w.Code)
		}
	}
}
