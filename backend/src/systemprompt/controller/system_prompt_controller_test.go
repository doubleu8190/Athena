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
	orgrepository "athena-golang/src/org/repository"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"
	sprepository "athena-golang/src/systemprompt/repository"
	spservice "athena-golang/src/systemprompt/service"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func init() { gin.SetMode(gin.TestMode) }

type spcRes struct{ n int64 }

func (r spcRes) LastInsertId() (int64, error) { return 0, nil }
func (r spcRes) RowsAffected() (int64, error) { return r.n, nil }

type spcRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *spcRows) Columns() []string { return r.cols }
func (r *spcRows) Close() error      { return nil }
func (r *spcRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type spcH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	spcOnce sync.Once
	spcMu   sync.Mutex
	spcHs   = map[string]*spcH{}
)

type spcDrv struct{}

func (d *spcDrv) Open(dsn string) (driver.Conn, error) {
	spcMu.Lock()
	h := spcHs[dsn]
	spcMu.Unlock()
	return &spcConn{h: h}, nil
}

type spcConn struct{ h *spcH }

func (c *spcConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *spcConn) Close() error                        { return nil }
func (c *spcConn) Begin() (driver.Tx, error)           { return &spcTx{}, nil }
func (c *spcConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &spcTx{}, nil
}
func (c *spcConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return spcRes{n: 1}, nil
}
func (c *spcConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &spcRows{}, nil
}

type spcTx struct{}

func (t *spcTx) Commit() error   { return nil }
func (t *spcTx) Rollback() error { return nil }

func TestSystemPromptController(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	spcOnce.Do(func() { sql.Register("sp_ctl_mock_pg", &spcDrv{}) })
	spcMu.Lock()
	spcHs[t.Name()] = &spcH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "count(*)"):
				return &spcRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, `from "auth_sessions"`):
				return &spcRows{cols: []string{"id", "user_id", "token_hash", "expires_at", "created_at"}, data: [][]driver.Value{{"ses1", "admin1", "h", now.Add(time.Hour), now}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &spcRows{cols: []string{"id", "status", "role", "created_at", "updated_at"}, data: [][]driver.Value{{"admin1", "active", "super_admin", now, now}}}, nil
			case strings.Contains(ql, "system_prompt_settings"):
				return &spcRows{cols: []string{"kind", "current_version_id"}, data: [][]driver.Value{{"main", "v1"}}}, nil
			default:
				return &spcRows{cols: []string{"id", "kind", "content", "created_at"}, data: [][]driver.Value{{"v1", "main", "Prompt", now}}}, nil
			}
		},
	}
	spcMu.Unlock()
	t.Cleanup(func() { spcMu.Lock(); delete(spcHs, t.Name()); spcMu.Unlock() })

	sqlDB, _ := sql.Open("sp_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	ctl := NewSystemPromptController(spservice.NewSystemPromptService(
		db, sprepository.NewSystemPromptVersionRepository(db), sprepository.NewSystemPromptSettingRepository(db),
		authrepository.NewAuthSessionRepository(db), orgrepository.NewUserRepository(db),
	))
	r := gin.New()
	var authCtx *secmodel.AuthContext
	r.Use(func(c *gin.Context) {
		if authCtx != nil {
			c.Set(filter.PreAuthContextAttr, authCtx)
		}
		c.Next()
	})
	ctl.RegisterRoutes(r)

	w := httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/admin/system-prompts/main", nil))
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("unauth: %d", w.Code)
	}
	authCtx = &secmodel.AuthContext{SessionID: "ses1", User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	for _, tc := range []struct {
		m, p, b string
		want    int
	}{
		{http.MethodGet, "/api/v1/admin/system-prompts/main", "", http.StatusOK},
		{http.MethodGet, "/api/v1/admin/system-prompts/main/versions?page=0", "", http.StatusUnprocessableEntity},
		{http.MethodGet, "/api/v1/admin/system-prompts/main/versions?page_size=200", "", http.StatusUnprocessableEntity},
		{http.MethodGet, "/api/v1/admin/system-prompts/main/versions?page=1&page_size=10", "", http.StatusOK},
		{http.MethodGet, "/api/v1/admin/system-prompts/main/versions/v1", "", http.StatusOK},
		{http.MethodPost, "/api/v1/admin/system-prompts/main/versions", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPost, "/api/v1/admin/system-prompts/main/versions", `{"content":"New","expected_current_version_id":"v1"}`, http.StatusOK},
		{http.MethodPost, "/api/v1/admin/system-prompts/main/restore", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPost, "/api/v1/admin/system-prompts/main/restore", `{"source_version_id":"v1","expected_current_version_id":"v1"}`, http.StatusOK},
	} {
		w = httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(tc.m, tc.p, strings.NewReader(tc.b)))
		if w.Code != tc.want {
			t.Fatalf("%s %s = %d, want %d (body=%s)", tc.m, tc.p, w.Code, tc.want, w.Body.String())
		}
	}
}
