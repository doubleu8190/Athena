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

	orgrepository "athena-golang/src/org/repository"
	prefrepository "athena-golang/src/preference/repository"
	prefservice "athena-golang/src/preference/service"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

var prefErrOnce sync.Once

type prefErrDrv struct{}

func (prefErrDrv) Open(string) (driver.Conn, error) { return prefErrConn{}, nil }

type prefErrConn struct{}

func (prefErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("x") }
func (prefErrConn) Close() error                        { return nil }
func (prefErrConn) Begin() (driver.Tx, error)           { return nil, errors.New("db err") }
func (prefErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return nil, errors.New("db err")
}
func (prefErrConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return nil, errors.New("db err")
}
func (prefErrConn) QueryContext(context.Context, string, []driver.NamedValue) (driver.Rows, error) {
	return nil, errors.New("db err")
}

func TestPreferenceControllerErrorBranches(t *testing.T) {
	gin.SetMode(gin.TestMode)
	prefErrOnce.Do(func() { sql.Register("pref_ctl_err_pg", prefErrDrv{}) })
	sqlDB, _ := sql.Open("pref_ctl_err_pg", "dsn")
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := prefservice.NewPreferenceService(db, prefrepository.NewUserWorkProfileRepository(db), prefrepository.NewUserMemoryRepository(db), orgrepository.NewUserRepository(db))
	ctl := NewPreferenceController(svc)

	withAuth := false
	r := gin.New()
	r.Use(func(c *gin.Context) {
		if withAuth {
			c.Set(filter.PreAuthContextAttr, &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u1", Role: secmodel.UserRoleMember}})
		}
		c.Next()
	})
	ctl.RegisterRoutes(r)

	routes := []struct{ method, path, body string }{
		{http.MethodGet, "/api/v1/me/preferences", ""},
		{http.MethodPut, "/api/v1/me/preferences", `{"custom_instructions":"a"}`},
		{http.MethodGet, "/api/v1/me/memories", ""},
		{http.MethodPost, "/api/v1/me/memories", `{"content":"a"}`},
		{http.MethodPatch, "/api/v1/me/memories/m1", `{"content":"a"}`},
		{http.MethodDelete, "/api/v1/me/memories/m1", ""},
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
