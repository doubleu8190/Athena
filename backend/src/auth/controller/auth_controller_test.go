package controller

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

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

func init() { gin.SetMode(gin.TestMode) }

type acRes struct{ n int64 }

func (r acRes) LastInsertId() (int64, error) { return 0, nil }
func (r acRes) RowsAffected() (int64, error) { return r.n, nil }

type acRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *acRows) Columns() []string { return r.cols }
func (r *acRows) Close() error      { return nil }
func (r *acRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type acSQLHandler struct {
	queryFn func(query string, args []driver.NamedValue) (driver.Rows, error)
}

var (
	acDrvOnce sync.Once
	acHMu     sync.Mutex
	acHs      = map[string]*acSQLHandler{}
)

type acSQLDriver struct{}

func (d *acSQLDriver) Open(dsn string) (driver.Conn, error) {
	acHMu.Lock()
	h := acHs[dsn]
	acHMu.Unlock()
	return &acSQLConn{h: h}, nil
}

type acSQLConn struct{ h *acSQLHandler }

func (c *acSQLConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *acSQLConn) Close() error                        { return nil }
func (c *acSQLConn) Begin() (driver.Tx, error)           { return &acSQLTx{}, nil }
func (c *acSQLConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &acSQLTx{}, nil
}
func (c *acSQLConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return acRes{n: 1}, nil
}
func (c *acSQLConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &acRows{}, nil
}

type acSQLTx struct{}

func (t *acSQLTx) Commit() error   { return nil }
func (t *acSQLTx) Rollback() error { return nil }

func TestAuthControllerRoutes(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	hasher := crypto.NewArgon2PasswordHasher()
	pwHash, _ := hasher.HashPassword("ValidPass12345")
	provider := "local"

	acDrvOnce.Do(func() { sql.Register("auth_ctl_mock_pg", &acSQLDriver{}) })
	acHMu.Lock()
	acHs[t.Name()] = &acSQLHandler{
		queryFn: func(query string, args []driver.NamedValue) (driver.Rows, error) {
			q := strings.ToLower(query)
			switch {
			case strings.Contains(q, `from "auth_sessions"`):
				return &acRows{
					cols: []string{"id", "user_id", "token_hash", "expires_at", "created_at"},
					data: [][]driver.Value{{"ses1", "u1", "h", now.Add(24 * time.Hour), now}},
				}, nil
			case strings.Contains(q, `from "users"`):
				return &acRows{
					cols: []string{"id", "email", "password_hash", "display_name", "status", "role", "auth_provider", "created_at", "updated_at"},
					data: [][]driver.Value{{"u1", "alice@corp.local", pwHash, "Alice", "active", "member", provider, now, now}},
				}, nil
			default:
				return &acRows{}, nil
			}
		},
	}
	acHMu.Unlock()
	t.Cleanup(func() { acHMu.Lock(); delete(acHs, t.Name()); acHMu.Unlock() })

	sqlDB, _ := sql.Open("auth_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	props := &config.AthenaProperties{Env: "development", AuthMockEnabled: true}
	um := orgrepository.NewUserRepository(db)
	dm := orgrepository.NewDepartmentRepository(db)
	udm := orgrepository.NewUserDepartmentRepository(db)
	dasm := orgrepository.NewDeptAdminScopeRepository(db)
	asm := authrepository.NewAuthSessionRepository(db)
	fc := orgclient.NewFeishuClient(props.Feishu)
	orgSvc := orgservice.NewOrgService(db, um, dm, udm, dasm, asm, fc)
	authSvc := authservice.NewAuthService(db, um, asm, orgSvc, fc, authservice.NewOAuthStateStore(nil, false), authservice.NewLoginRateLimiter(nil, false), hasher, props)
	ctl := NewAuthController(authSvc, orgSvc, props)

	r := gin.New()
	var injectAuth *secmodel.AuthContext
	r.Use(func(c *gin.Context) {
		if injectAuth != nil {
			c.Set(filter.PreAuthContextAttr, injectAuth)
		}
		c.Next()
	})
	ctl.RegisterRoutes(r)

	// GET providers
	w := httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/auth/providers", nil))
	if w.Code != http.StatusOK {
		t.Fatalf("providers: %d", w.Code)
	}

	// POST login invalid json & valid
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/api/v1/auth/login", strings.NewReader("{bad")))
	if w.Code != http.StatusUnprocessableEntity {
		t.Fatalf("login bad json: %d", w.Code)
	}
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/api/v1/auth/login", strings.NewReader(`{"email":"alice@corp.local","password":"ValidPass12345"}`)))
	if w.Code != http.StatusOK {
		t.Fatalf("login ok: %d %s", w.Code, w.Body.String())
	}

	// Feishu authorize (disabled -> 409) & callback error
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/auth/feishu/authorize", nil))
	if w.Code != http.StatusConflict {
		t.Fatalf("feishu authorize disabled: %d", w.Code)
	}
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/auth/feishu/callback?error=access_denied", nil))
	if w.Code != http.StatusBadRequest {
		t.Fatalf("feishu callback error: %d", w.Code)
	}
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/auth/feishu/callback?code=c&state=s", nil))
	if w.Code != http.StatusConflict {
		t.Fatalf("feishu callback disabled: %d", w.Code)
	}

	// Logout
	reqLogout := httptest.NewRequest(http.MethodPost, "/api/v1/auth/logout", nil)
	reqLogout.AddCookie(&http.Cookie{Name: filter.DefaultCookieName, Value: "tok"})
	w = httptest.NewRecorder()
	r.ServeHTTP(w, reqLogout)
	if w.Code != http.StatusNoContent {
		t.Fatalf("logout: %d", w.Code)
	}

	// Unauthenticated Me / UpdateMe / ChangePassword -> 401
	for _, tc := range []struct{ m, p, b string }{
		{http.MethodGet, "/api/v1/auth/me", ""},
		{http.MethodPatch, "/api/v1/auth/me", `{}`},
		{http.MethodPost, "/api/v1/auth/password", `{}`},
	} {
		w = httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(tc.m, tc.p, strings.NewReader(tc.b)))
		if w.Code != http.StatusUnauthorized {
			t.Fatalf("%s %s unauth: %d", tc.m, tc.p, w.Code)
		}
	}

	// Authenticated Me / UpdateMe / ChangePassword
	injectAuth = &secmodel.AuthContext{
		SessionID: "ses1",
		User:      secmodel.AuthUser{ID: "u1", Email: "alice@corp.local", DisplayName: "Alice", Role: secmodel.UserRoleMember, AuthProvider: "local", CreatedAt: now},
	}
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/auth/me", nil))
	if w.Code != http.StatusOK {
		t.Fatalf("me: %d %s", w.Code, w.Body.String())
	}
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodPatch, "/api/v1/auth/me", strings.NewReader(`{"display_name":"Alice2"}`)))
	if w.Code != http.StatusOK {
		t.Fatalf("update me: %d %s", w.Code, w.Body.String())
	}
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/api/v1/auth/password", strings.NewReader(`{"current_password":"ValidPass12345","new_password":"NewValidPass123!"}`)))
	if w.Code != http.StatusNoContent {
		t.Fatalf("change password: %d %s", w.Code, w.Body.String())
	}

	// Mock users & mock login
	provider = "mock"
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/auth/mock/users", nil))
	if w.Code != http.StatusOK {
		t.Fatalf("mock users: %d", w.Code)
	}
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/api/v1/auth/mock/login", strings.NewReader(`{"user_id":""}`)))
	if w.Code != http.StatusUnprocessableEntity {
		t.Fatalf("mock login invalid: %d", w.Code)
	}
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/api/v1/auth/mock/login", strings.NewReader(`{"user_id":"u1"}`)))
	if w.Code != http.StatusOK {
		t.Fatalf("mock login ok: %d %s", w.Code, w.Body.String())
	}
}
