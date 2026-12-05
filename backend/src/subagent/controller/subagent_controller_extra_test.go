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

var subErrOnce sync.Once

type subErrDrv struct{}

func (subErrDrv) Open(string) (driver.Conn, error) { return subErrConn{}, nil }

type subErrConn struct{}

func (subErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("x") }
func (subErrConn) Close() error                        { return nil }
func (subErrConn) Begin() (driver.Tx, error)           { return nil, errors.New("db err") }
func (subErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return nil, errors.New("db err")
}
func (subErrConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return nil, errors.New("db err")
}
func (subErrConn) QueryContext(context.Context, string, []driver.NamedValue) (driver.Rows, error) {
	return nil, errors.New("db err")
}

func TestSubagentControllerErrorBranches(t *testing.T) {
	gin.SetMode(gin.TestMode)
	subErrOnce.Do(func() { sql.Register("sub_ctl_err_pg", subErrDrv{}) })
	sqlDB, _ := sql.Open("sub_ctl_err_pg", "dsn")
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	accSvc := accservice.NewAccessPolicyService(db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db), accrepository.NewResourceVisibilityGrantRepository(db))
	svc := subservice.NewSubagentService(db, subrepository.NewSubagentRepository(db), mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), llmrepository.NewLlmModelProfileVersionRepository(db), accSvc)
	ctl := NewSubagentController(svc)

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
		{http.MethodGet, "/api/v1/admin/subagents", ""},
		{http.MethodPost, "/api/v1/admin/subagents", `{"slug":"s","name":"n","description":"d","system_prompt":"p"}`},
		{http.MethodGet, "/api/v1/admin/subagents/sub1", ""},
		{http.MethodPatch, "/api/v1/admin/subagents/sub1", `{"name":"n"}`},
		{http.MethodDelete, "/api/v1/admin/subagents/sub1", ""},
		{http.MethodGet, "/api/v1/admin/subagents/tool-catalog", ""},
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
