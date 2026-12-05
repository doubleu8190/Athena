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
	"athena-golang/src/config"
	kbrepository "athena-golang/src/knowledge/repository"
	kbpipe "athena-golang/src/knowledge/pipeline"
	kbservice "athena-golang/src/knowledge/service"
	orgrepository "athena-golang/src/org/repository"
	projrepository "athena-golang/src/project/repository"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func TestKnowledgeControllersErrorBranches(t *testing.T) {
	gin.SetMode(gin.TestMode)
	kbcOnce.Do(func() { sql.Register("kb_ctl_mock_pg", &kbcDrv{}) })
	kbcMu.Lock()
	kbcHs[t.Name()] = &kbcH{
		queryFn: func(string, []driver.NamedValue) (driver.Rows, error) {
			return nil, errors.New("db err")
		},
	}
	kbcMu.Unlock()
	t.Cleanup(func() { kbcMu.Lock(); delete(kbcHs, t.Name()); kbcMu.Unlock() })

	sqlDB, _ := sql.Open("kb_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	store := newTestMemStorage(t)
	accSvc := accservice.NewAccessPolicyService(db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db), accrepository.NewResourceVisibilityGrantRepository(db))
	bm := kbrepository.NewKnowledgeBaseRepository(db)
	kbSvc := kbservice.NewKnowledgeService(db, bm, kbrepository.NewProjectKnowledgeBaseRepository(db), projrepository.NewProjectRepository(db), accSvc)
	docSvc := kbservice.NewKnowledgeDocumentService(db, bm, kbrepository.NewKnowledgeDocumentRepository(db), kbrepository.NewKnowledgeDocumentVersionRepository(db), kbrepository.NewKnowledgeSourceRepository(db), kbrepository.NewKnowledgeJobRepository(db), kbrepository.NewKnowledgeRequestRepository(db), accSvc, store)
	searchSvc := kbservice.NewKnowledgeSearchService(bm, kbrepository.NewKnowledgeChunkRepository(db), accSvc, nil, nil, kbpipe.NewChineseTokenizer(), 0.35, config.RerankProperties{})

	withAuth := false
	r := gin.New()
	r.Use(func(c *gin.Context) {
		if withAuth {
			c.Set(filter.PreAuthContextAttr, &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u1", Role: secmodel.UserRoleSuperAdmin}})
		}
		c.Next()
	})
	NewKnowledgeController(kbSvc, docSvc, searchSvc).RegisterRoutes(r)
	NewProjectKnowledgeController(kbSvc).RegisterRoutes(r)

	routes := []struct{ method, path, body string }{
		{http.MethodPost, "/api/v1/knowledge-bases", `{"name":"a"}`},
		{http.MethodGet, "/api/v1/knowledge-bases", ""},
		{http.MethodGet, "/api/v1/knowledge-bases/kb1", ""},
		{http.MethodPatch, "/api/v1/knowledge-bases/kb1", `{"name":"a"}`},
		{http.MethodDelete, "/api/v1/knowledge-bases/kb1", ""},
		{http.MethodPost, "/api/v1/knowledge-bases/kb1/documents/text", `{"title":"t","text":"b"}`},
		{http.MethodPost, "/api/v1/knowledge-bases/kb1/documents/upload", ""},
		{http.MethodPost, "/api/v1/knowledge-bases/kb1/documents/d1/versions/upload", ""},
		{http.MethodPost, "/api/v1/knowledge-bases/kb1/documents/d1/versions/text", `{"text":"b"}`},
		{http.MethodGet, "/api/v1/knowledge-bases/kb1/documents", ""},
		{http.MethodGet, "/api/v1/knowledge-bases/kb1/documents/d1", ""},
		{http.MethodGet, "/api/v1/knowledge-bases/kb1/documents/d1/versions", ""},
		{http.MethodPost, "/api/v1/knowledge-bases/kb1/documents/d1/versions/v1/retry", ""},
		{http.MethodPatch, "/api/v1/knowledge-bases/kb1/documents/d1", `{"title":"t"}`},
		{http.MethodDelete, "/api/v1/knowledge-bases/kb1/documents/d1", ""},
		{http.MethodGet, "/api/v1/knowledge-bases/kb1/documents/d1/download", ""},
		{http.MethodGet, "/api/v1/knowledge-bases/kb1/documents/d1/versions/v1/source", ""},
		{http.MethodGet, "/api/v1/knowledge-bases/kb1/chunks/c1", ""},
		{http.MethodPost, "/api/v1/knowledge-bases/search", `{"query":"hi"}`},
		{http.MethodPost, "/api/v1/knowledge-bases/kb1/search", `{"query":"hi"}`},
		{http.MethodGet, "/api/v1/projects/p1/knowledge-bases", ""},
		{http.MethodPut, "/api/v1/projects/p1/knowledge-bases/kb1", ""},
		{http.MethodDelete, "/api/v1/projects/p1/knowledge-bases/kb1", ""},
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

	// 2. Authenticated with bad JSON (on JSON routes) & service errors (on all routes)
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
			t.Fatalf("%s %s db err expected >=400, got %d", rt.method, rt.path, w.Code)
		}
	}

	// Upload routes with valid multipart file -> hits service error branch
	for _, path := range []string{"/api/v1/knowledge-bases/kb1/documents/upload", "/api/v1/knowledge-bases/kb1/documents/d1/versions/upload"} {
		buf, ct := makeKBMultipart(t, "a.txt", []byte("hi"))
		req := httptest.NewRequest(http.MethodPost, path, buf)
		req.Header.Set("Content-Type", ct)
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		if w.Code < 400 {
			t.Fatalf("%s expected error, got %d", path, w.Code)
		}
	}
}
