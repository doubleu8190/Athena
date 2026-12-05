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
	mcprepository "athena-golang/src/mcp/repository"
	orgrepository "athena-golang/src/org/repository"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"
	toolservice "athena-golang/src/tool/service"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func init() { gin.SetMode(gin.TestMode) }

type tcRes struct{ n int64 }

func (r tcRes) LastInsertId() (int64, error) { return 0, nil }
func (r tcRes) RowsAffected() (int64, error) { return r.n, nil }

type tcRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *tcRows) Columns() []string { return r.cols }
func (r *tcRows) Close() error      { return nil }
func (r *tcRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type tcH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	tcOnce sync.Once
	tcMu   sync.Mutex
	tcHs   = map[string]*tcH{}
)

type tcDrv struct{}

func (d *tcDrv) Open(dsn string) (driver.Conn, error) {
	tcMu.Lock()
	h := tcHs[dsn]
	tcMu.Unlock()
	return &tcConn{h: h}, nil
}

type tcConn struct{ h *tcH }

func (c *tcConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *tcConn) Close() error                        { return nil }
func (c *tcConn) Begin() (driver.Tx, error)           { return &tcTx{}, nil }
func (c *tcConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &tcTx{}, nil
}
func (c *tcConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return tcRes{n: 2}, nil
}
func (c *tcConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &tcRows{}, nil
}

type tcTx struct{}

func (t *tcTx) Commit() error   { return nil }
func (t *tcTx) Rollback() error { return nil }

func TestToolController(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	tcOnce.Do(func() { sql.Register("tool_ctl_mock_pg", &tcDrv{}) })
	tcMu.Lock()
	tcHs[t.Name()] = &tcH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, `from "users"`):
				return &tcRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"admin1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "mcp_servers"`):
				return &tcRows{cols: []string{"id", "name", "enabled", "visibility_scope"}, data: [][]driver.Value{{"srv1", "Srv1", true, "company"}}}, nil
			case strings.Contains(ql, `from "mcp_tools"`):
				return &tcRows{
					cols: []string{"id", "server_id", "remote_name", "model_name", "description", "requires_approval", "created_at"},
					data: [][]driver.Value{{"t1", "srv1", "echo", "mcp_echo", "d", false, now}},
				}, nil
			default:
				return &tcRows{}, nil
			}
		},
	}
	tcMu.Unlock()
	t.Cleanup(func() { tcMu.Lock(); delete(tcHs, t.Name()); tcMu.Unlock() })

	sqlDB, _ := sql.Open("tool_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	accSvc := accservice.NewAccessPolicyService(
		db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db),
		accrepository.NewResourceVisibilityGrantRepository(db),
	)
	ctl := NewToolController(toolservice.NewToolGovernanceService(db, mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), accSvc))

	r := gin.New()
	var authCtx *secmodel.AuthContext
	r.Use(func(c *gin.Context) {
		if authCtx != nil {
			c.Set(filter.PreAuthContextAttr, authCtx)
		}
		c.Next()
	})
	ctl.RegisterRoutes(r)

	for _, tc := range []struct{ m, p string }{
		{http.MethodGet, "/api/v1/admin/tools"},
		{http.MethodGet, "/api/v1/admin/tools/t1"},
		{http.MethodPatch, "/api/v1/admin/tools/t1"},
		{http.MethodPatch, "/api/v1/admin/tools/batch-approval"},
		{http.MethodGet, "/api/v1/tools"},
		{http.MethodGet, "/api/v1/tools/t1"},
	} {
		w := httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(tc.m, tc.p, nil))
		if w.Code != http.StatusUnauthorized {
			t.Fatalf("unauth %s %s: %d", tc.m, tc.p, w.Code)
		}
	}

	authCtx = &secmodel.AuthContext{User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	for _, tc := range []struct {
		m, p, b string
		want    int
	}{
		{http.MethodGet, "/api/v1/admin/tools?server_id=srv1", "", http.StatusOK},
		{http.MethodGet, "/api/v1/admin/tools/t1", "", http.StatusOK},
		{http.MethodPatch, "/api/v1/admin/tools/t1", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPatch, "/api/v1/admin/tools/t1", `{"requires_approval":true,"display_name":"Echo","result_labels":{"ok":"状态"}}`, http.StatusOK},
		{http.MethodPatch, "/api/v1/admin/tools/batch-approval", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPatch, "/api/v1/admin/tools/batch-approval", `{"tool_ids":["t1"],"requires_approval":true}`, http.StatusOK},
		{http.MethodGet, "/api/v1/tools", "", http.StatusOK},
		{http.MethodGet, "/api/v1/tools/t1", "", http.StatusOK},
	} {
		w := httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(tc.m, tc.p, strings.NewReader(tc.b)))
		if w.Code != tc.want {
			t.Fatalf("%s %s = %d, want %d (body=%s)", tc.m, tc.p, w.Code, tc.want, w.Body.String())
		}
	}
}
