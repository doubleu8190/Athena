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
	orgrepository "athena-golang/src/org/repository"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"
	skillrepository "athena-golang/src/skill/repository"
	skillservice "athena-golang/src/skill/service"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func TestSkillControllerErrorBranches(t *testing.T) {
	gin.SetMode(gin.TestMode)
	skcOnce.Do(func() { sql.Register("skill_ctl_mock_pg", &skcDrv{}) })
	skcMu.Lock()
	skcHs[t.Name()] = &skcH{
		queryFn: func(string, []driver.NamedValue) (driver.Rows, error) {
			return nil, errors.New("db err")
		},
	}
	skcMu.Unlock()
	t.Cleanup(func() { skcMu.Lock(); delete(skcHs, t.Name()); skcMu.Unlock() })

	sqlDB, _ := sql.Open("skill_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	store := newTestMemStorage(t)
	accSvc := accservice.NewAccessPolicyService(db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db), accrepository.NewResourceVisibilityGrantRepository(db))
	sm := skillrepository.NewSkillRepository(db)
	vm := skillrepository.NewSkillVersionRepository(db)
	ctl := NewSkillController(skillservice.NewSkillService(db, sm, vm, skillrepository.NewSkillExecutionRepository(db), accSvc, store), skillservice.NewPersonalSkillService(db, sm, vm))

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
		{http.MethodGet, "/api/v1/skills", ""},
		{http.MethodGet, "/api/v1/me/skills", ""},
		{http.MethodPost, "/api/v1/me/skills/parse", ""},
		{http.MethodPost, "/api/v1/me/skills", `{"slug":"s","name":"n","description":"d","guide":"g"}`},
		{http.MethodGet, "/api/v1/me/skills/sk1", ""},
		{http.MethodPost, "/api/v1/me/skills/sk1/versions", `{"name":"n","description":"d","guide":"g"}`},
		{http.MethodPatch, "/api/v1/me/skills/sk1", `{"enabled":true}`},
		{http.MethodDelete, "/api/v1/me/skills/sk1", ""},
		{http.MethodGet, "/api/v1/admin/skills", ""},
		{http.MethodPost, "/api/v1/admin/skills/import", ""},
		{http.MethodPost, "/api/v1/admin/skills/parse-markdown", ""},
		{http.MethodPost, "/api/v1/admin/skills/markdown", `{"slug":"s","name":"n","description":"d","guide":"g"}`},
		{http.MethodGet, "/api/v1/admin/skills/sk1", ""},
		{http.MethodPost, "/api/v1/admin/skills/sk1/versions", ""},
		{http.MethodPost, "/api/v1/admin/skills/sk1/versions/markdown", `{"name":"n","description":"d","guide":"g"}`},
		{http.MethodGet, "/api/v1/admin/skills/sk1/versions", ""},
		{http.MethodGet, "/api/v1/admin/skills/sk1/versions/v1", ""},
		{http.MethodPatch, "/api/v1/admin/skills/sk1", `{"enabled":true}`},
		{http.MethodDelete, "/api/v1/admin/skills/sk1", ""},
		{http.MethodGet, "/api/v1/admin/skill-executions/tc1", ""},
		{http.MethodGet, "/api/v1/admin/skill-executions/tc1/log", ""},
	}

	// 1. All unauthenticated -> 401
	for _, rt := range routes {
		req := httptest.NewRequest(rt.method, rt.path, strings.NewReader(rt.body))
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		if w.Code != http.StatusUnauthorized {
			t.Fatalf("%s %s expected 401, got %d", rt.method, rt.path, w.Code)
		}
	}

	// 2. Authenticated: bad JSON + service errors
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

	// Multipart error branches (invalid visibility_grants, bad md, bad zip)
	for _, tc := range []struct {
		path, field, filename string
		content               []byte
		extra                 map[string]string
	}{
		{"/api/v1/me/skills/parse", "file", "a.txt", []byte("x"), nil},
		{"/api/v1/admin/skills/parse-markdown", "file", "a.txt", []byte("x"), nil},
		{"/api/v1/admin/skills/import", "package", "a.zip", []byte("bad"), map[string]string{"owner_department_id": "d1", "visibility_grants": "{bad"}},
		{"/api/v1/admin/skills/import", "package", "a.zip", []byte("bad"), nil},
		{"/api/v1/admin/skills/sk1/versions", "package", "a.zip", []byte("bad"), nil},
	} {
		buf, ct := makeMultipart(t, tc.field, tc.filename, tc.content, tc.extra)
		req := httptest.NewRequest(http.MethodPost, tc.path, buf)
		req.Header.Set("Content-Type", ct)
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		if w.Code < 400 {
			t.Fatalf("%s expected error, got %d", tc.path, w.Code)
		}
	}
	if _, err := readMultipartBytes(nil); err == nil {
		t.Fatal("expected error for nil file header")
	}
}
