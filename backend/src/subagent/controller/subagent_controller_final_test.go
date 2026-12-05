package controller

import (
	"database/sql"
	"database/sql/driver"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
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

func TestSubagentControllerFinalErrors(t *testing.T) {
	sacOnce.Do(func() { sql.Register("subagent_ctl_mock_pg", &sacDrv{}) })
	sacMu.Lock()
	sacHs[t.Name()] = &sacH{
		queryFn: func(string, []driver.NamedValue) (driver.Rows, error) {
			return nil, errors.New("db err")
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

	// Unauth on remaining endpoints
	for _, tc := range []struct{ m, p string }{
		{http.MethodGet, "/api/v1/admin/subagents/available-tools"},
		{http.MethodPost, "/api/v1/admin/subagents"},
		{http.MethodGet, "/api/v1/admin/subagents/sa1"},
		{http.MethodPatch, "/api/v1/admin/subagents/sa1"},
		{http.MethodPut, "/api/v1/admin/subagents/sa1/enabled"},
		{http.MethodDelete, "/api/v1/admin/subagents/sa1"},
	} {
		w := httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(tc.m, tc.p, nil))
		if w.Code != http.StatusUnauthorized {
			t.Fatalf("unauth %s %s: %d", tc.m, tc.p, w.Code)
		}
	}

	// Authenticated DB error responses
	authCtx = &secmodel.AuthContext{User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	for _, tc := range []struct{ m, p, b string }{
		{http.MethodGet, "/api/v1/admin/subagents/available-tools", ""},
		{http.MethodPost, "/api/v1/admin/subagents", `{"slug":"s","name":"N","description":"D","system_prompt":"P"}`},
		{http.MethodGet, "/api/v1/admin/subagents/sa1", ""},
		{http.MethodPatch, "/api/v1/admin/subagents/sa1", `{"name":"N"}`},
		{http.MethodPut, "/api/v1/admin/subagents/sa1/enabled", `{"enabled":true}`},
		{http.MethodDelete, "/api/v1/admin/subagents/sa1", ""},
	} {
		w := httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(tc.m, tc.p, strings.NewReader(tc.b)))
		if w.Code < 400 {
			t.Fatalf("expected error for %s %s, got %d", tc.m, tc.p, w.Code)
		}
	}
}
