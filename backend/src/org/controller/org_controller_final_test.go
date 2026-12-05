package controller

import (
	"database/sql"
	"database/sql/driver"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	authrepository "athena-golang/src/auth/repository"
	orgrepository "athena-golang/src/org/repository"
	orgservice "athena-golang/src/org/service"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func TestOrgControllerFinalErrors(t *testing.T) {
	ocOnce.Do(func() { sql.Register("org_ctl_mock_pg", &ocDrv{}) })
	ocMu.Lock()
	ocHs[t.Name()] = &ocHandler{
		queryFn: func(string, []driver.NamedValue) (driver.Rows, error) {
			return nil, errors.New("db err")
		},
	}
	ocMu.Unlock()
	t.Cleanup(func() { ocMu.Lock(); delete(ocHs, t.Name()); ocMu.Unlock() })

	sqlDB, _ := sql.Open("org_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := orgservice.NewOrgService(
		db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db),
		authrepository.NewAuthSessionRepository(db), nil,
	)
	ctl := NewOrgController(svc)
	r := gin.New()
	r.Use(func(c *gin.Context) {
		c.Set(filter.PreAuthContextAttr, &secmodel.AuthContext{SessionID: "s1", User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}})
		c.Next()
	})
	ctl.RegisterRoutes(r)

	for _, tc := range []struct{ m, p, b string }{
		{http.MethodGet, "/api/v1/admin/org/departments", ""},
		{http.MethodGet, "/api/v1/admin/org/users", ""},
		{http.MethodPut, "/api/v1/admin/org/users/u1/role", `{"role":"member"}`},
		{http.MethodPut, "/api/v1/admin/org/users/u1/status", `{"status":"active"}`},
	} {
		w := httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(tc.m, tc.p, strings.NewReader(tc.b)))
		if w.Code < 400 {
			t.Fatalf("expected error for %s %s, got %d", tc.m, tc.p, w.Code)
		}
	}
}
