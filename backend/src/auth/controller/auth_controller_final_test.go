package controller

import (
	"database/sql"
	"database/sql/driver"
	"io"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
	"time"
	"unsafe"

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

type acFinalRT func(*http.Request) (*http.Response, error)

func (f acFinalRT) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestAuthControllerFeishuRedirectAndErrors(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	acDrvOnce.Do(func() { sql.Register("auth_ctl_mock_pg", &acSQLDriver{}) })
	acHMu.Lock()
	acHs[t.Name()] = &acSQLHandler{
		queryFn: func(query string, _ []driver.NamedValue) (driver.Rows, error) {
			q := strings.ToLower(query)
			if strings.Contains(q, "count(*)") {
				return &acRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			}
			if strings.Contains(q, `from "users"`) {
				return &acRows{
					cols: []string{"id", "email", "display_name", "status", "role", "auth_provider", "feishu_union_id", "created_at", "updated_at"},
					data: [][]driver.Value{{"u1", "alice@corp.local", "Alice", "active", "member", "feishu", "un1", now, now}},
				}, nil
			}
			return &acRows{}, nil
		},
	}
	acHMu.Unlock()
	t.Cleanup(func() { acHMu.Lock(); delete(acHs, t.Name()); acHMu.Unlock() })

	sqlDB, _ := sql.Open("auth_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	props := &config.AthenaProperties{
		Env:             "development",
		AuthMockEnabled: false,
		Feishu:          config.FeishuProperties{Enabled: true, AppID: "app1", AppSecret: "sec1", RedirectURI: "https://app.local/cb"},
	}
	um := orgrepository.NewUserRepository(db)
	asm := authrepository.NewAuthSessionRepository(db)
	fc := orgclient.NewFeishuClient(props.Feishu)
	hcField := reflect.ValueOf(fc).Elem().FieldByName("httpClient")
	*(**http.Client)(unsafe.Pointer(hcField.UnsafeAddr())) = &http.Client{
		Transport: acFinalRT(func(r *http.Request) (*http.Response, error) {
			h := http.Header{"Content-Type": []string{"application/json"}}
			switch {
			case strings.Contains(r.URL.Path, "tenant_access_token"):
				return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"code":0,"tenant_access_token":"t1","expire":7200}`))}, nil
			case strings.Contains(r.URL.Path, "oidc/access_token"):
				return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"code":0,"data":{"access_token":"ut1"}}`))}, nil
			case strings.Contains(r.URL.Path, "user_info"):
				return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"code":0,"data":{"union_id":"un1","open_id":"op1","name":"Alice","email":"alice@corp.local"}}`))}, nil
			}
			return &http.Response{StatusCode: 500, Header: h, Body: io.NopCloser(strings.NewReader(""))}, nil
		}),
	}
	stateStore := authservice.NewOAuthStateStore(nil, false)
	orgSvc := orgservice.NewOrgService(db, um, orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db), asm, fc)
	authSvc := authservice.NewAuthService(db, um, asm, orgSvc, fc, stateStore, authservice.NewLoginRateLimiter(nil, false), crypto.NewArgon2PasswordHasher(), props)
	ctl := NewAuthController(authSvc, orgSvc, props)

	r := gin.New()
	r.Use(func(c *gin.Context) {
		c.Set(filter.PreAuthContextAttr, &secmodel.AuthContext{SessionID: "ses1", User: secmodel.AuthUser{ID: "u1", Role: secmodel.UserRoleMember}})
		c.Next()
	})
	ctl.RegisterRoutes(r)

	// FeishuAuthorize -> 302 redirect
	w := httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/auth/feishu/authorize?return_to=/chat", nil))
	if w.Code != http.StatusFound {
		t.Fatalf("expected 302 on FeishuAuthorize, got %d %s", w.Code, w.Body.String())
	}

	// FeishuCallback -> 302 redirect to /chat
	st, err := stateStore.Issue("feishu", "/chat")
	if err != nil {
		t.Fatal(err)
	}
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/auth/feishu/callback?code=c1&state="+st, nil))
	if w.Code != http.StatusFound || w.Header().Get("Location") != "/chat" {
		t.Fatalf("expected 302 to /chat on FeishuCallback, got %d loc=%q body=%s", w.Code, w.Header().Get("Location"), w.Body.String())
	}

	// Error paths: Login wrong creds, UpdateMe bad JSON, ChangePassword bad JSON, MockUsers/MockLogin disabled
	for _, tc := range []struct {
		m, p, b string
	}{
		{http.MethodPost, "/api/v1/auth/login", `{"email":"alice@corp.local","password":"wrong"}`},
		{http.MethodPatch, "/api/v1/auth/me", "{bad"},
		{http.MethodPost, "/api/v1/auth/password", "{bad"},
		{http.MethodGet, "/api/v1/auth/mock/users", ""},
		{http.MethodPost, "/api/v1/auth/mock/login", `{"user_id":"u1"}`},
	} {
		w = httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(tc.m, tc.p, strings.NewReader(tc.b)))
		if w.Code < 400 {
			t.Fatalf("expected error for %s %s, got %d", tc.m, tc.p, w.Code)
		}
	}
}
