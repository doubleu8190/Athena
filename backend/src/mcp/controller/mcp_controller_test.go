package controller

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	accrepository "athena-golang/src/access/repository"
	accservice "athena-golang/src/access/service"
	"athena-golang/src/config"
	mcpclient "athena-golang/src/mcp/client"
	mcprepository "athena-golang/src/mcp/repository"
	mcpservice "athena-golang/src/mcp/service"
	orgrepository "athena-golang/src/org/repository"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func init() { gin.SetMode(gin.TestMode) }

type mcRes struct{ n int64 }

func (r mcRes) LastInsertId() (int64, error) { return 0, nil }
func (r mcRes) RowsAffected() (int64, error) { return r.n, nil }

type mcRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *mcRows) Columns() []string { return r.cols }
func (r *mcRows) Close() error      { return nil }
func (r *mcRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type mcHandler struct {
	queryFn func(q string, args []driver.NamedValue) (driver.Rows, error)
}

var (
	mcOnce sync.Once
	mcMu   sync.Mutex
	mcHs   = map[string]*mcHandler{}
)

type mcDrv struct{}

func (d *mcDrv) Open(dsn string) (driver.Conn, error) {
	mcMu.Lock()
	h := mcHs[dsn]
	mcMu.Unlock()
	return &mcConn{h: h}, nil
}

type mcConn struct{ h *mcHandler }

func (c *mcConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *mcConn) Close() error                        { return nil }
func (c *mcConn) Begin() (driver.Tx, error)           { return &mcTx{}, nil }
func (c *mcConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &mcTx{}, nil
}
func (c *mcConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return mcRes{n: 1}, nil
}
func (c *mcConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &mcRows{}, nil
}

type mcTx struct{}

func (t *mcTx) Commit() error   { return nil }
func (t *mcTx) Rollback() error { return nil }

func TestMcpController(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	dir := t.TempDir()
	script := filepath.Join(dir, "mcp_ctl.sh")
	sh := `#!/bin/sh
while IFS= read -r line; do
  case "$line" in
    *'"method":"initialize"'*) echo '{"jsonrpc":"2.0","id":1,"result":{"capabilities":{"tools":{}}}}' ;;
    *'"method":"tools/list"'*) echo '{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"ping","inputSchema":{"type":"object"}}]}}' ;;
  esac
done
`
	_ = os.WriteFile(script, []byte(sh), 0o700)
	cfgJSON := `{"command":"` + script + `","args":[],"cwd":"` + dir + `"}`

	mcOnce.Do(func() { sql.Register("mcp_ctl_mock_pg", &mcDrv{}) })
	mcMu.Lock()
	mcHs[t.Name()] = &mcHandler{
		queryFn: func(q string, args []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, `from "users"`):
				return &mcRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"admin1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "mcp_servers"`):
				return &mcRows{
					cols: []string{"id", "name", "transport", "config_json", "config_version", "enabled", "visibility_scope", "created_at", "updated_at"},
					data: [][]driver.Value{{"s1", "Srv", "stdio", cfgJSON, int64(1), true, "company", now, now}},
				}, nil
			default:
				return &mcRows{}, nil
			}
		},
	}
	mcMu.Unlock()
	t.Cleanup(func() { mcMu.Lock(); delete(mcHs, t.Name()); mcMu.Unlock() })

	sqlDB, _ := sql.Open("mcp_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	accSvc := accservice.NewAccessPolicyService(
		db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db),
		accrepository.NewResourceVisibilityGrantRepository(db),
	)
	svc := mcpservice.NewMcpService(db, mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), accSvc, mcpclient.NewMcpTransportClient(config.MCPProperties{}), nil)
	ctl := NewMcpController(svc)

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
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/admin/mcp/servers", nil))
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("unauth: %d", w.Code)
	}

	authCtx = &secmodel.AuthContext{User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	for _, tc := range []struct {
		m, p, b string
		want    int
	}{
		{http.MethodPost, "/api/v1/admin/mcp/servers", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPost, "/api/v1/admin/mcp/servers", `{"name":"Srv","transport":"stdio","command":"` + script + `","cwd":"` + dir + `"}`, http.StatusCreated},
		{http.MethodGet, "/api/v1/admin/mcp/servers?enabled=bad", "", http.StatusUnprocessableEntity},
		{http.MethodGet, "/api/v1/admin/mcp/servers?enabled=true", "", http.StatusOK},
		{http.MethodGet, "/api/v1/admin/mcp/servers/s1", "", http.StatusOK},
		{http.MethodPatch, "/api/v1/admin/mcp/servers/s1", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPatch, "/api/v1/admin/mcp/servers/s1", `{"name":"Srv2"}`, http.StatusOK},
		{http.MethodPut, "/api/v1/admin/mcp/servers/s1/enabled", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPut, "/api/v1/admin/mcp/servers/s1/enabled", `{"enabled":true}`, http.StatusOK},
		{http.MethodPost, "/api/v1/admin/mcp/servers/s1/rediscover", "", http.StatusOK},
		{http.MethodGet, "/api/v1/admin/mcp/servers/s1/tools", "", http.StatusOK},
		{http.MethodDelete, "/api/v1/admin/mcp/servers/s1", "", http.StatusNoContent},
	} {
		w = httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(tc.m, tc.p, strings.NewReader(tc.b)))
		if w.Code != tc.want {
			t.Fatalf("%s %s = %d, want %d (body=%s)", tc.m, tc.p, w.Code, tc.want, w.Body.String())
		}
	}
}
