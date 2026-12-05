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

	accrepository "athena-golang/src/access/repository"
	accservice "athena-golang/src/access/service"
	"athena-golang/src/config"
	mcpclient "athena-golang/src/mcp/client"
	mcprepository "athena-golang/src/mcp/repository"
	mcpservice "athena-golang/src/mcp/service"
	orgrepository "athena-golang/src/org/repository"
	"athena-golang/src/security/crypto"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

var mcpErrOnce sync.Once

type mcpErrDrv struct{}

func (mcpErrDrv) Open(string) (driver.Conn, error) { return mcpErrConn{}, nil }

type mcpErrConn struct{}

func (mcpErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("x") }
func (mcpErrConn) Close() error                        { return nil }
func (mcpErrConn) Begin() (driver.Tx, error)           { return nil, errors.New("db err") }
func (mcpErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return nil, errors.New("db err")
}
func (mcpErrConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return nil, errors.New("db err")
}
func (mcpErrConn) QueryContext(context.Context, string, []driver.NamedValue) (driver.Rows, error) {
	return nil, errors.New("db err")
}

func TestMcpControllerErrorBranches(t *testing.T) {
	gin.SetMode(gin.TestMode)
	mcpErrOnce.Do(func() { sql.Register("mcp_ctl_err_pg", mcpErrDrv{}) })
	sqlDB, _ := sql.Open("mcp_ctl_err_pg", "dsn")
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	accSvc := accservice.NewAccessPolicyService(db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db), accrepository.NewResourceVisibilityGrantRepository(db))
	cipher, _ := crypto.FromEncodedKey("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", 1)
	svc := mcpservice.NewMcpService(db, mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), accSvc, mcpclient.NewMcpTransportClient(config.MCPProperties{}), cipher)
	ctl := NewMcpController(svc)

	withAuth := false
	r := gin.New()
	r.Use(func(c *gin.Context) {
		if withAuth {
			c.Set(filter.PreAuthContextAttr, &secmodel.AuthContext{User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}})
		}
		c.Next()
	})
	ctl.RegisterRoutes(r)

	routes := []struct{ method, path, body string }{
		{http.MethodPost, "/api/v1/admin/mcp/servers", `{"name":"s"}`},
		{http.MethodGet, "/api/v1/admin/mcp/servers", ""},
		{http.MethodGet, "/api/v1/admin/mcp/servers/srv1", ""},
		{http.MethodPut, "/api/v1/admin/mcp/servers/srv1", `{"name":"s"}`},
		{http.MethodPut, "/api/v1/admin/mcp/servers/srv1/enabled", `{"enabled":true}`},
		{http.MethodPost, "/api/v1/admin/mcp/servers/srv1/rediscover", ""},
		{http.MethodDelete, "/api/v1/admin/mcp/servers/srv1", ""},
		{http.MethodGet, "/api/v1/admin/mcp/servers/srv1/tools", ""},
	}

	for _, rt := range routes {
		req := httptest.NewRequest(rt.method, rt.path, strings.NewReader(rt.body))
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		if w.Code != http.StatusUnauthorized {
			t.Fatalf("%s %s expected 401, got %d", rt.method, rt.path, w.Code)
		}
	}

	withAuth = true
	for _, rt := range routes {
		if rt.body != "" {
			reqBad := httptest.NewRequest(rt.method, rt.path, strings.NewReader("{bad"))
			reqBad.Header.Set("Content-Type", "application/json")
			wBad := httptest.NewRecorder()
			r.ServeHTTP(wBad, reqBad)
			if wBad.Code < 400 {
				t.Fatalf("%s %s bad json expected 4xx, got %d", rt.method, rt.path, wBad.Code)
			}
		}
		req := httptest.NewRequest(rt.method, rt.path, strings.NewReader(rt.body))
		if rt.body != "" {
			req.Header.Set("Content-Type", "application/json")
		}
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		if w.Code < 400 {
			t.Fatalf("%s %s expected error, got %d", rt.method, rt.path, w.Code)
		}
	}
}
