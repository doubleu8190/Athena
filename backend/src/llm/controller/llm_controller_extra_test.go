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
	llmrepository "athena-golang/src/llm/repository"
	llmservice "athena-golang/src/llm/service"
	orgrepository "athena-golang/src/org/repository"
	"athena-golang/src/security/crypto"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

var llmErrOnce sync.Once

type llmErrDrv struct{}

func (llmErrDrv) Open(string) (driver.Conn, error) { return llmErrConn{}, nil }

type llmErrConn struct{}

func (llmErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("x") }
func (llmErrConn) Close() error                        { return nil }
func (llmErrConn) Begin() (driver.Tx, error)           { return nil, errors.New("db err") }
func (llmErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return nil, errors.New("db err")
}
func (llmErrConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return nil, errors.New("db err")
}
func (llmErrConn) QueryContext(context.Context, string, []driver.NamedValue) (driver.Rows, error) {
	return nil, errors.New("db err")
}

func TestLlmControllerErrorBranches(t *testing.T) {
	gin.SetMode(gin.TestMode)
	llmErrOnce.Do(func() { sql.Register("llm_ctl_err_pg", llmErrDrv{}) })
	sqlDB, _ := sql.Open("llm_ctl_err_pg", "dsn")
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	cipher, _ := crypto.FromEncodedKey("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", 1)
	svc := llmservice.NewModelProfileService(db, llmrepository.NewLlmModelProfileVersionRepository(db), llmrepository.NewLlmDefaultModelProfileRepository(db), llmrepository.NewLlmCompressionPolicyVersionRepository(db), llmrepository.NewLlmCurrentCompressionPolicyRepository(db), authrepository.NewAuthSessionRepository(db), orgrepository.NewUserRepository(db), cipher)
	ctl := NewLlmController(svc)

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
		{http.MethodGet, "/api/v1/models", ""},
		{http.MethodGet, "/api/v1/admin/llm/model-profiles", ""},
		{http.MethodPost, "/api/v1/admin/llm/model-profiles", `{"name":"x"}`},
		{http.MethodPut, "/api/v1/admin/llm/model-profiles/p1/enabled", `{"enabled":true}`},
		{http.MethodPatch, "/api/v1/admin/llm/model-profiles/p1", `{"name":"x"}`},
		{http.MethodDelete, "/api/v1/admin/llm/model-profiles/p1", ""},
		{http.MethodPut, "/api/v1/admin/llm/model-profiles/default", `{"profile_id":"p1"}`},
		{http.MethodGet, "/api/v1/admin/llm/compression-policy", ""},
		{http.MethodPut, "/api/v1/admin/llm/compression-policy", `{"compression_model_profile_id":"p1"}`},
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
