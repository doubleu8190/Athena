package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"net/http"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"
	"unsafe"

	authrepository "athena-golang/src/auth/repository"
	"athena-golang/src/config"
	orgclient "athena-golang/src/org/client"
	orgrepository "athena-golang/src/org/repository"
	orgservice "athena-golang/src/org/service"
	"athena-golang/src/security/crypto"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type afRes struct{ n int64 }

func (r afRes) LastInsertId() (int64, error) { return 0, nil }
func (r afRes) RowsAffected() (int64, error) { return r.n, nil }

type afRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *afRows) Columns() []string { return r.cols }
func (r *afRows) Close() error      { return nil }
func (r *afRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type afH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	afOnce sync.Once
	afMu   sync.Mutex
	afHs   = map[string]*afH{}
)

type afDrv struct{}

func (d *afDrv) Open(dsn string) (driver.Conn, error) {
	afMu.Lock()
	h := afHs[dsn]
	afMu.Unlock()
	return &afConn{h: h}, nil
}

type afConn struct{ h *afH }

func (c *afConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *afConn) Close() error                        { return nil }
func (c *afConn) Begin() (driver.Tx, error)           { return &afTx{}, nil }
func (c *afConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &afTx{}, nil
}
func (c *afConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return afRes{n: 1}, nil
}
func (c *afConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &afRows{}, nil
}

type afTx struct{}

func (t *afTx) Commit() error   { return nil }
func (t *afTx) Rollback() error { return nil }

type afRT func(*http.Request) (*http.Response, error)

func (f afRT) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestHandleFeishuCallbackFull(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	userMode := "new" // new | existing_active | existing_disabled

	afOnce.Do(func() { sql.Register("auth_feishu_mock_pg", &afDrv{}) })
	afMu.Lock()
	afHs[t.Name()] = &afH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "count(*)"):
				return &afRows{cols: []string{"count"}, data: [][]driver.Value{{int64(0)}}}, nil
			case strings.Contains(ql, `from "users"`):
				if userMode == "new" {
					return &afRows{cols: []string{"id"}}, nil
				}
				st := "active"
				if userMode == "existing_disabled" {
					st = "disabled"
				}
				return &afRows{
					cols: []string{"id", "email", "display_name", "status", "role", "auth_provider", "external_union_id", "external_open_id", "created_at", "updated_at"},
					data: [][]driver.Value{{"u_fs", "fs@co.com", "FS", st, "member", "feishu", "un_1", "ou_1", now, now}},
				}, nil
			default:
				return &afRows{}, nil
			}
		},
	}
	afMu.Unlock()
	t.Cleanup(func() { afMu.Lock(); delete(afHs, t.Name()); afMu.Unlock() })

	sqlDB, _ := sql.Open("auth_feishu_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	fc := orgclient.NewFeishuClient(config.FeishuProperties{
		Enabled:     true,
		AppID:       "cli_app",
		AppSecret:   strings.Repeat("s", 12),
		RedirectURI: "https://app.local/cb",
		BaseURL:     "https://feishu.local",
	})
	v := reflect.ValueOf(fc).Elem().FieldByName("httpClient")
	cli := &http.Client{Transport: afRT(func(r *http.Request) (*http.Response, error) {
		var body string
		switch {
		case strings.Contains(r.URL.Path, "tenant_access_token"):
			body = `{"code":0,"tenant_access_token":"app_tok","expire":7200}`
		case strings.Contains(r.URL.Path, "oidc/access_token"):
			body = `{"code":0,"data":{"access_token":"user_tok"}}`
		case strings.Contains(r.URL.Path, "user_info"):
			body = `{"code":0,"data":{"union_id":"un_1","open_id":"ou_1","name":"Alice","email":"alice@co.com","avatar_url":"https://img/a","employee_no":"E01"}}`
		default:
			body = `{"code":0,"data":{}}`
		}
		return &http.Response{StatusCode: 200, Header: http.Header{"Content-Type": []string{"application/json"}}, Body: io.NopCloser(strings.NewReader(body))}, nil
	})}
	reflect.NewAt(v.Type(), unsafe.Pointer(v.UnsafeAddr())).Elem().Set(reflect.ValueOf(cli))

	um := orgrepository.NewUserRepository(db)
	asm := authrepository.NewAuthSessionRepository(db)
	orgSvc := orgservice.NewOrgService(db, um, orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db), asm, fc)
	stateStore := NewOAuthStateStore(nil, false)
	svc := NewAuthService(db, um, asm, orgSvc, fc, stateStore, NewLoginRateLimiter(nil, false), crypto.NewArgon2PasswordHasher(), &config.AthenaProperties{})

	// Invalid code / state
	if _, err := svc.HandleFeishuCallback("", "st"); err == nil {
		t.Fatal("expected invalid_oauth_callback")
	}
	if _, err := svc.HandleFeishuCallback("code", "bad-state"); err == nil {
		t.Fatal("expected invalid_oauth_state")
	}

	// BuildFeishuAuthorizeURL + new user creation
	if u, err := svc.BuildFeishuAuthorizeURL("/chat"); err != nil || !strings.Contains(u, "cli_app") {
		t.Fatalf("BuildFeishuAuthorizeURL failed: %q %v", u, err)
	}
	st1, _ := stateStore.Issue("feishu", "/chat")
	res1, err := svc.HandleFeishuCallback("code1", st1)
	if err != nil || res1.ReturnTo != "/chat" || res1.Issued.User.AuthProvider != "feishu" {
		t.Fatalf("HandleFeishuCallback new user failed: %+v %v", res1, err)
	}

	// Existing active feishu user update
	userMode = "existing_active"
	st2, _ := stateStore.Issue("feishu", "/home")
	res2, err := svc.HandleFeishuCallback("code2", st2)
	if err != nil || res2.Issued.User.ID != "u_fs" {
		t.Fatalf("HandleFeishuCallback existing user failed: %+v %v", res2, err)
	}

	// Existing disabled feishu user -> 403 user_disabled
	userMode = "existing_disabled"
	st3, _ := stateStore.Issue("feishu", "/home")
	if _, err := svc.HandleFeishuCallback("code3", st3); err == nil {
		t.Fatal("expected user_disabled")
	}
}
