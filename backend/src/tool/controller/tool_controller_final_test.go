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

func TestToolControllerErrorResponses(t *testing.T) {
	tcOnce.Do(func() { sql.Register("tool_ctl_mock_pg", &tcDrv{}) })
	tcMu.Lock()
	tcHs[t.Name()] = &tcH{
		queryFn: func(string, []driver.NamedValue) (driver.Rows, error) {
			return nil, errors.New("db err")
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
	r.Use(func(c *gin.Context) {
		c.Set(filter.PreAuthContextAttr, &secmodel.AuthContext{User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}})
		c.Next()
	})
	ctl.RegisterRoutes(r)

	for _, tc := range []struct{ m, p, b string }{
		{http.MethodGet, "/api/v1/admin/tools", ""},
		{http.MethodGet, "/api/v1/admin/tools/t1", ""},
		{http.MethodPatch, "/api/v1/admin/tools/t1", `{"requires_approval":true}`},
		{http.MethodGet, "/api/v1/tools", ""},
		{http.MethodGet, "/api/v1/tools/t1", ""},
	} {
		w := httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(tc.m, tc.p, strings.NewReader(tc.b)))
		if w.Code < 400 {
			t.Fatalf("expected error status for %s %s, got %d", tc.m, tc.p, w.Code)
		}
	}

	// Forbidden on batch-approval for non-admin
	r2 := gin.New()
	r2.Use(func(c *gin.Context) {
		c.Set(filter.PreAuthContextAttr, &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u1", Role: secmodel.UserRoleMember}})
		c.Next()
	})
	ctl.RegisterRoutes(r2)
	w2 := httptest.NewRecorder()
	r2.ServeHTTP(w2, httptest.NewRequest(http.MethodPatch, "/api/v1/admin/tools/batch-approval", strings.NewReader(`{"tool_ids":["t1"],"requires_approval":true}`)))
	if w2.Code != http.StatusForbidden {
		t.Fatalf("expected 403 on batch-approval for member, got %d", w2.Code)
	}
}
