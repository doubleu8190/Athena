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

	accrepository "athena-golang/src/access/repository"
	accservice "athena-golang/src/access/service"
	llmrepository "athena-golang/src/llm/repository"
	mcprepository "athena-golang/src/mcp/repository"
	orgrepository "athena-golang/src/org/repository"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"
	subrepository "athena-golang/src/subagent/repository"
	subservice "athena-golang/src/subagent/service"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func init() { gin.SetMode(gin.TestMode) }

type sacRes struct{ n int64 }

func (r sacRes) LastInsertId() (int64, error) { return 0, nil }
func (r sacRes) RowsAffected() (int64, error) { return r.n, nil }

type sacRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *sacRows) Columns() []string { return r.cols }
func (r *sacRows) Close() error      { return nil }
func (r *sacRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type sacH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	sacOnce sync.Once
	sacMu   sync.Mutex
	sacHs   = map[string]*sacH{}
)

type sacDrv struct{}

func (d *sacDrv) Open(dsn string) (driver.Conn, error) {
	sacMu.Lock()
	h := sacHs[dsn]
	sacMu.Unlock()
	return &sacConn{h: h}, nil
}

type sacConn struct{ h *sacH }

func (c *sacConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *sacConn) Close() error                        { return nil }
func (c *sacConn) Begin() (driver.Tx, error)           { return &sacTx{}, nil }
func (c *sacConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &sacTx{}, nil
}
func (c *sacConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return sacRes{n: 1}, nil
}
func (c *sacConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &sacRows{}, nil
}

type sacTx struct{}

func (t *sacTx) Commit() error   { return nil }
func (t *sacTx) Rollback() error { return nil }

func TestSubagentController(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	sacOnce.Do(func() { sql.Register("subagent_ctl_mock_pg", &sacDrv{}) })
	sacMu.Lock()
	sacHs[t.Name()] = &sacH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "count(*)"):
				return &sacRows{cols: []string{"count"}, data: [][]driver.Value{{int64(0)}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &sacRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"admin1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "subagents"`):
				return &sacRows{
					cols: []string{"id", "slug", "name", "description", "system_prompt", "enabled", "visibility_scope", "version", "created_at", "updated_at"},
					data: [][]driver.Value{{"sa1", "res", "Res", "D", "P", true, "company", int64(1), now, now}},
				}, nil
			default:
				return &sacRows{}, nil
			}
		},
	}
	sacMu.Unlock()
	t.Cleanup(func() { sacMu.Lock(); delete(sacHs, t.Name()); sacMu.Unlock() })

	sqlDB, _ := sql.Open("subagent_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	accSvc := accservice.NewAccessPolicyService(
		db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db),
		accrepository.NewResourceVisibilityGrantRepository(db),
	)
	ctl := NewSubagentController(subservice.NewSubagentService(
		db, subrepository.NewSubagentRepository(db), mcprepository.NewMcpServerRepository(db),
		mcprepository.NewMcpToolRepository(db), llmrepository.NewLlmModelProfileVersionRepository(db), accSvc,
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
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/admin/subagents", nil))
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("unauth: %d", w.Code)
	}
	authCtx = &secmodel.AuthContext{User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	for _, tc := range []struct {
		m, p, b string
		want    int
	}{
		{http.MethodGet, "/api/v1/admin/subagents?enabled=bad", "", http.StatusUnprocessableEntity},
		{http.MethodGet, "/api/v1/admin/subagents?enabled=true", "", http.StatusOK},
		{http.MethodGet, "/api/v1/admin/subagents/available-tools", "", http.StatusOK},
		{http.MethodPost, "/api/v1/admin/subagents", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPost, "/api/v1/admin/subagents", `{"slug":"res2","name":"Res","description":"D","system_prompt":"P"}`, http.StatusCreated},
		{http.MethodGet, "/api/v1/admin/subagents/sa1", "", http.StatusOK},
		{http.MethodPatch, "/api/v1/admin/subagents/sa1", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPatch, "/api/v1/admin/subagents/sa1", `{"name":"Res2"}`, http.StatusOK},
		{http.MethodPut, "/api/v1/admin/subagents/sa1/enabled", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPut, "/api/v1/admin/subagents/sa1/enabled", `{"enabled":true}`, http.StatusOK},
		{http.MethodDelete, "/api/v1/admin/subagents/sa1", "", http.StatusNoContent},
	} {
		w = httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(tc.m, tc.p, strings.NewReader(tc.b)))
		if w.Code != tc.want {
			t.Fatalf("%s %s = %d, want %d (body=%s)", tc.m, tc.p, w.Code, tc.want, w.Body.String())
		}
	}
}
