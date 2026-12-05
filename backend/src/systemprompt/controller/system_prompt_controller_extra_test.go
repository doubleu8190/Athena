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

var spErrOnce sync.Once

type spErrDrv struct{}

func (spErrDrv) Open(string) (driver.Conn, error) { return spErrConn{}, nil }

type spErrConn struct{}

func (spErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("x") }
func (spErrConn) Close() error                        { return nil }
func (spErrConn) Begin() (driver.Tx, error)           { return nil, errors.New("db err") }
func (spErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return nil, errors.New("db err")
}
func (spErrConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return nil, errors.New("db err")
}
func (spErrConn) QueryContext(context.Context, string, []driver.NamedValue) (driver.Rows, error) {
	return nil, errors.New("db err")
}

func TestSystemPromptControllerErrorBranches(t *testing.T) {
	gin.SetMode(gin.TestMode)
	spErrOnce.Do(func() { sql.Register("sp_ctl_err_pg", spErrDrv{}) })
	sqlDB, _ := sql.Open("sp_ctl_err_pg", "dsn")
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := spservice.NewSystemPromptService(db, sprepository.NewSystemPromptVersionRepository(db), sprepository.NewSystemPromptSettingRepository(db), authrepository.NewAuthSessionRepository(db), orgrepository.NewUserRepository(db))
	ctl := NewSystemPromptController(svc)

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
		{http.MethodGet, "/api/v1/admin/system-prompts/main", ""},
		{http.MethodGet, "/api/v1/admin/system-prompts/main/versions", ""},
		{http.MethodGet, "/api/v1/admin/system-prompts/main/versions/v1", ""},
		{http.MethodPost, "/api/v1/admin/system-prompts/main/versions", `{"content":"hi"}`},
		{http.MethodPost, "/api/v1/admin/system-prompts/main/restore", `{"version_id":"v1"}`},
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
