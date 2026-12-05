package controller

import (
	"bytes"
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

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

type kbcRes struct{ n int64 }

func (r kbcRes) LastInsertId() (int64, error) { return 0, nil }
func (r kbcRes) RowsAffected() (int64, error) { return r.n, nil }

type kbcRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *kbcRows) Columns() []string { return r.cols }
func (r *kbcRows) Close() error      { return nil }
func (r *kbcRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type kbcH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	kbcOnce sync.Once
	kbcMu   sync.Mutex
	kbcHs   = map[string]*kbcH{}
)

type kbcDrv struct{}

func (d *kbcDrv) Open(dsn string) (driver.Conn, error) {
	kbcMu.Lock()
	h := kbcHs[dsn]
	kbcMu.Unlock()
	return &kbcConn{h: h}, nil
}

type kbcConn struct{ h *kbcH }

func (c *kbcConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *kbcConn) Close() error                        { return nil }
func (c *kbcConn) Begin() (driver.Tx, error)           { return &kbcTx{}, nil }
func (c *kbcConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &kbcTx{}, nil
}
func (c *kbcConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return kbcRes{n: 1}, nil
}
func (c *kbcConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &kbcRows{}, nil
}

type kbcTx struct{}

func (t *kbcTx) Commit() error   { return nil }
func (t *kbcTx) Rollback() error { return nil }

func makeKBMultipart(t *testing.T, filename string, content []byte) (*bytes.Buffer, string) {
	t.Helper()
	var buf bytes.Buffer
	w := multipart.NewWriter(&buf)
	fw, _ := w.CreateFormFile("file", filename)
	_, _ = fw.Write(content)
	_ = w.Close()
	return &buf, w.FormDataContentType()
}

func TestKnowledgeControllers(t *testing.T) {
	gin.SetMode(gin.TestMode)
	now := time.Now().UTC().Truncate(time.Second)
	verState := "failed"

	kbcOnce.Do(func() { sql.Register("kb_ctl_mock_pg", &kbcDrv{}) })
	kbcMu.Lock()
	kbcHs[t.Name()] = &kbcH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "count(*)"):
				return &kbcRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &kbcRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"u1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "projects"`):
				return &kbcRows{cols: []string{"id", "owner_id", "name", "created_at", "updated_at"}, data: [][]driver.Value{{"p1", "u1", "P1", now, now}}}, nil
			case strings.Contains(ql, "project_knowledge_bases"):
				return &kbcRows{cols: []string{"knowledge_base_id"}, data: [][]driver.Value{{"kb1"}}}, nil
			case strings.Contains(ql, "knowledge_chunks"):
				return &kbcRows{cols: []string{"id", "knowledge_base_id", "document_id", "document_title", "version_id", "chunk_index", "content", "locator", "score"}, data: [][]driver.Value{{"c1", "kb1", "d1", "Doc", "v1", int64(1), "hi", `{"chunk_index":1}`, float64(0.9)}}}, nil
			case strings.Contains(ql, "knowledge_bases"):
				return &kbcRows{cols: []string{"id", "owner_id", "name", "visibility_scope", "created_at", "updated_at"}, data: [][]driver.Value{{"kb1", "u1", "KB", "personal", now, now}}}, nil
			case strings.Contains(ql, "knowledge_documents"):
				return &kbcRows{cols: []string{"id", "owner_id", "knowledge_base_id", "title", "active_version_id", "created_at", "updated_at"}, data: [][]driver.Value{{"d1", "u1", "kb1", "Doc", "v1", now, now}}}, nil
			case strings.Contains(ql, "knowledge_document_versions"):
				return &kbcRows{cols: []string{"id", "document_id", "owner_id", "source_id", "state", "created_at"}, data: [][]driver.Value{{"v1", "d1", "u1", "src1", verState, now}}}, nil
			case strings.Contains(ql, "knowledge_sources"):
				return &kbcRows{cols: []string{"id", "owner_id", "storage_key", "filename", "media_type", "created_at"}, data: [][]driver.Value{{"src1", "u1", "knowledge/dl.txt", "dl.txt", "text/plain", now}}}, nil
			case strings.Contains(ql, "knowledge_requests"):
				return &kbcRows{cols: []string{"owner_id"}}, nil
			default:
				return &kbcRows{}, nil
			}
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
	_ = store.PutBytes(context.Background(), "knowledge/dl.txt", []byte("file bytes"), "text/plain")
	accSvc := accservice.NewAccessPolicyService(
		db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db),
		accrepository.NewResourceVisibilityGrantRepository(db),
	)
	bm := kbrepository.NewKnowledgeBaseRepository(db)
	dm := kbrepository.NewKnowledgeDocumentRepository(db)
	vm := kbrepository.NewKnowledgeDocumentVersionRepository(db)
	sm := kbrepository.NewKnowledgeSourceRepository(db)
	jm := kbrepository.NewKnowledgeJobRepository(db)
	rm := kbrepository.NewKnowledgeRequestRepository(db)
	cm := kbrepository.NewKnowledgeChunkRepository(db)

	kbSvc := kbservice.NewKnowledgeService(db, bm, kbrepository.NewProjectKnowledgeBaseRepository(db), projrepository.NewProjectRepository(db), accSvc)
	docSvc := kbservice.NewKnowledgeDocumentService(db, bm, dm, vm, sm, jm, rm, accSvc, store)
	searchSvc := kbservice.NewKnowledgeSearchService(bm, cm, accSvc, nil, nil, kbpipe.NewChineseTokenizer(), 0.35, config.RerankProperties{})

	withAuth := true
	r := gin.New()
	r.Use(func(c *gin.Context) {
		if withAuth {
			c.Set(filter.PreAuthContextAttr, &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u1", Role: secmodel.UserRoleSuperAdmin}})
		}
		c.Next()
	})
	NewKnowledgeController(kbSvc, docSvc, searchSvc).RegisterRoutes(r)
	NewProjectKnowledgeController(kbSvc).RegisterRoutes(r)

	doJSON := func(method, path, body string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, path, strings.NewReader(body))
		if body != "" {
			req.Header.Set("Content-Type", "application/json")
		}
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		return w
	}

	withAuth = false
	if w := doJSON(http.MethodGet, "/api/v1/knowledge-bases", ""); w.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401")
	}
	withAuth = true

	if w := doJSON(http.MethodPost, "/api/v1/knowledge-bases", `{"name":"KB1"}`); w.Code != http.StatusCreated {
		t.Fatalf("CreateBase: %d %s", w.Code, w.Body.String())
	}
	if w := doJSON(http.MethodGet, "/api/v1/knowledge-bases?page=1&page_size=10", ""); w.Code != http.StatusOK {
		t.Fatalf("ListBases: %d", w.Code)
	}
	if w := doJSON(http.MethodGet, "/api/v1/knowledge-bases/kb1", ""); w.Code != http.StatusOK {
		t.Fatalf("GetBase: %d", w.Code)
	}
	if w := doJSON(http.MethodPatch, "/api/v1/knowledge-bases/kb1", `{"name":"KB2"}`); w.Code != http.StatusOK {
		t.Fatalf("PatchBase: %d", w.Code)
	}
	if w := doJSON(http.MethodPost, "/api/v1/knowledge-bases/kb1/documents/text", `{"title":"Doc","text":"Body"}`); w.Code != http.StatusCreated {
		t.Fatalf("CreateTextDocument: %d %s", w.Code, w.Body.String())
	}
	ubuf, uct := makeKBMultipart(t, "u.txt", []byte("upload text"))
	req := httptest.NewRequest(http.MethodPost, "/api/v1/knowledge-bases/kb1/documents/upload", ubuf)
	req.Header.Set("Content-Type", uct)
	w := httptest.NewRecorder()
	r.ServeHTTP(w, req)
	if w.Code != http.StatusCreated {
		t.Fatalf("UploadDocument: %d %s", w.Code, w.Body.String())
	}

	rbuf, rct := makeKBMultipart(t, "r.txt", []byte("replace text"))
	req = httptest.NewRequest(http.MethodPost, "/api/v1/knowledge-bases/kb1/documents/d1/versions/upload", rbuf)
	req.Header.Set("Content-Type", rct)
	w = httptest.NewRecorder()
	r.ServeHTTP(w, req)
	if w.Code != http.StatusAccepted {
		t.Fatalf("ReplaceUploadDocument: %d %s", w.Code, w.Body.String())
	}

	if w := doJSON(http.MethodPost, "/api/v1/knowledge-bases/kb1/documents/d1/versions/text", `{"text":"v2"}`); w.Code != http.StatusAccepted {
		t.Fatalf("ReplaceTextDocument: %d", w.Code)
	}
	if w := doJSON(http.MethodGet, "/api/v1/knowledge-bases/kb1/documents", ""); w.Code != http.StatusOK {
		t.Fatalf("ListDocuments: %d", w.Code)
	}
	if w := doJSON(http.MethodGet, "/api/v1/knowledge-bases/kb1/documents/d1", ""); w.Code != http.StatusOK {
		t.Fatalf("GetDocument: %d", w.Code)
	}
	if w := doJSON(http.MethodGet, "/api/v1/knowledge-bases/kb1/documents/d1/versions", ""); w.Code != http.StatusOK {
		t.Fatalf("ListVersions: %d", w.Code)
	}
	if w := doJSON(http.MethodPost, "/api/v1/knowledge-bases/kb1/documents/d1/versions/v1/retry", ""); w.Code != http.StatusAccepted {
		t.Fatalf("RetryVersion: %d %s", w.Code, w.Body.String())
	}
	if w := doJSON(http.MethodPatch, "/api/v1/knowledge-bases/kb1/documents/d1", `{"title":"Renamed"}`); w.Code != http.StatusOK {
		t.Fatalf("PatchDocument: %d", w.Code)
	}
	if w := doJSON(http.MethodGet, "/api/v1/knowledge-bases/kb1/documents/d1/download", ""); w.Code != http.StatusOK || w.Body.String() != "file bytes" {
		t.Fatalf("DownloadDocument: %d %q", w.Code, w.Body.String())
	}
	if w := doJSON(http.MethodGet, "/api/v1/knowledge-bases/kb1/documents/d1/versions/v1/source", ""); w.Code != http.StatusOK {
		t.Fatalf("DownloadVersionSource: %d", w.Code)
	}
	if w := doJSON(http.MethodGet, "/api/v1/knowledge-bases/kb1/chunks/c1", ""); w.Code != http.StatusOK {
		t.Fatalf("GetChunk: %d", w.Code)
	}
	if w := doJSON(http.MethodPost, "/api/v1/knowledge-bases/search", `{"query":"hi","top_k":5}`); w.Code != http.StatusOK {
		t.Fatalf("Search: %d", w.Code)
	}
	if w := doJSON(http.MethodPost, "/api/v1/knowledge-bases/kb1/search", `{"query":"hi","limit":5}`); w.Code != http.StatusOK {
		t.Fatalf("SearchInBase: %d", w.Code)
	}
	if w := doJSON(http.MethodDelete, "/api/v1/knowledge-bases/kb1/documents/d1", ""); w.Code != http.StatusNoContent {
		t.Fatalf("DeleteDocument: %d", w.Code)
	}
	if w := doJSON(http.MethodDelete, "/api/v1/knowledge-bases/kb1", ""); w.Code != http.StatusNoContent {
		t.Fatalf("DeleteBase: %d", w.Code)
	}

	// ProjectKnowledgeController
	if w := doJSON(http.MethodGet, "/api/v1/projects/p1/knowledge-bases", ""); w.Code != http.StatusOK {
		t.Fatalf("ListProjectKnowledgeBases: %d", w.Code)
	}
	if w := doJSON(http.MethodPut, "/api/v1/projects/p1/knowledge-bases/kb1", ""); w.Code != http.StatusNoContent {
		t.Fatalf("BindKnowledgeBase: %d", w.Code)
	}
	if w := doJSON(http.MethodDelete, "/api/v1/projects/p1/knowledge-bases/kb1", ""); w.Code != http.StatusNoContent {
		t.Fatalf("UnbindKnowledgeBase: %d", w.Code)
	}
}
