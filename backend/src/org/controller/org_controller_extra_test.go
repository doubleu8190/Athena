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
	"athena-golang/src/config"
	orgclient "athena-golang/src/org/client"
	orgrepository "athena-golang/src/org/repository"
	orgservice "athena-golang/src/org/service"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

var orgErrOnce sync.Once

type orgErrDrv struct{}

func (orgErrDrv) Open(string) (driver.Conn, error) { return orgErrConn{}, nil }

type orgErrConn struct{}

func (orgErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("x") }
func (orgErrConn) Close() error                        { return nil }
func (orgErrConn) Begin() (driver.Tx, error)           { return nil, errors.New("db err") }
func (orgErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return nil, errors.New("db err")
}
func (orgErrConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return nil, errors.New("db err")
}
func (orgErrConn) QueryContext(context.Context, string, []driver.NamedValue) (driver.Rows, error) {
	return nil, errors.New("db err")
}

func TestOrgControllerErrorBranches(t *testing.T) {
	gin.SetMode(gin.TestMode)
	orgErrOnce.Do(func() { sql.Register("org_ctl_err_pg", orgErrDrv{}) })
	sqlDB, _ := sql.Open("org_ctl_err_pg", "dsn")
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := orgservice.NewOrgService(db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db), authrepository.NewAuthSessionRepository(db), orgclient.NewFeishuClient(config.FeishuProperties{}))
	ctl := NewOrgController(svc)

	withAuth := false
	r := gin.New()
	r.Use(func(c *gin.Context) {
		if withAuth {
			c.Set(filter.PreAuthContextAttr, &secmodel.AuthContext{SessionID: "s1", User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}})
		}
		c.Next()
	})
	ctl.RegisterRoutes(r)

	routes := []struct{ method, path, body string }{
		{http.MethodGet, "/api/v1/admin/org/departments", ""},
		{http.MethodGet, "/api/v1/admin/org/users", ""},
		{http.MethodPut, "/api/v1/admin/org/users/u1/role", `{"role":"member"}`},
		{http.MethodPut, "/api/v1/admin/org/users/u1/status", `{"status":"active"}`},
		{http.MethodPost, "/api/v1/admin/org/sync", ""},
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
