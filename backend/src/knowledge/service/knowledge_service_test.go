package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"strings"
	"sync"
	"testing"
	"time"

	accrepository "athena-golang/src/access/repository"
	accservice "athena-golang/src/access/service"
	"athena-golang/src/config"
	kbrepository "athena-golang/src/knowledge/repository"
	kbmodel "athena-golang/src/knowledge/model"
	kbpipe "athena-golang/src/knowledge/pipeline"
	orgrepository "athena-golang/src/org/repository"
	projrepository "athena-golang/src/project/repository"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type kbsRes struct{ n int64 }

func (r kbsRes) LastInsertId() (int64, error) { return 0, nil }
func (r kbsRes) RowsAffected() (int64, error) { return r.n, nil }

type kbsRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *kbsRows) Columns() []string { return r.cols }
func (r *kbsRows) Close() error      { return nil }
func (r *kbsRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type kbsH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	kbsOnce sync.Once
	kbsMu   sync.Mutex
	kbsHs   = map[string]*kbsH{}
)

type kbsDrv struct{}

func (d *kbsDrv) Open(dsn string) (driver.Conn, error) {
	kbsMu.Lock()
	h := kbsHs[dsn]
	kbsMu.Unlock()
	return &kbsConn{h: h}, nil
}

type kbsConn struct{ h *kbsH }

func (c *kbsConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *kbsConn) Close() error                        { return nil }
func (c *kbsConn) Begin() (driver.Tx, error)           { return &kbsTx{}, nil }
func (c *kbsConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &kbsTx{}, nil
}
func (c *kbsConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return kbsRes{n: 1}, nil
}
func (c *kbsConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &kbsRows{}, nil
}

type kbsTx struct{}

func (t *kbsTx) Commit() error   { return nil }
func (t *kbsTx) Rollback() error { return nil }

func TestKnowledgeServices(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	var docPending any = nil
	verState := "ready"
	reqFound := false

	kbsOnce.Do(func() { sql.Register("kb_svc_mock_pg", &kbsDrv{}) })
	kbsMu.Lock()
	kbsHs[t.Name()] = &kbsH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "count(*)"):
				return &kbsRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &kbsRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"u1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "projects"`):
				return &kbsRows{cols: []string{"id", "owner_id", "name", "created_at", "updated_at"}, data: [][]driver.Value{{"p1", "u1", "P1", now, now}}}, nil
			case strings.Contains(ql, "project_knowledge_bases"):
				return &kbsRows{cols: []string{"knowledge_base_id"}, data: [][]driver.Value{{"kb1"}}}, nil
			case strings.Contains(ql, "knowledge_chunks"):
				return &kbsRows{
					cols: []string{"id", "knowledge_base_id", "document_id", "document_title", "version_id", "chunk_index", "content", "locator", "score"},
					data: [][]driver.Value{{"c1", "kb1", "d1", "Doc1", "v1", int64(1), "Go search guide", `{"chunk_index":1,"heading":"Intro"}`, float64(0.9)}},
				}, nil
			case strings.Contains(ql, "knowledge_bases"):
				return &kbsRows{cols: []string{"id", "owner_id", "name", "visibility_scope", "created_at", "updated_at"}, data: [][]driver.Value{{"kb1", "u1", "KB1", "personal", now, now}}}, nil
			case strings.Contains(ql, "knowledge_documents"):
				return &kbsRows{cols: []string{"id", "owner_id", "knowledge_base_id", "title", "active_version_id", "pending_version_id", "created_at", "updated_at"}, data: [][]driver.Value{{"d1", "u1", "kb1", "Doc1", "v1", docPending, now, now}}}, nil
			case strings.Contains(ql, "knowledge_document_versions"):
				return &kbsRows{cols: []string{"id", "document_id", "owner_id", "source_id", "state", "created_at"}, data: [][]driver.Value{{"v1", "d1", "u1", "src1", verState, now}}}, nil
			case strings.Contains(ql, "knowledge_sources"):
				return &kbsRows{cols: []string{"id", "owner_id", "storage_key", "filename", "media_type", "created_at"}, data: [][]driver.Value{{"src1", "u1", "knowledge/test.txt", "test.txt", "text/plain", now}}}, nil
			case strings.Contains(ql, "knowledge_requests"):
				if !reqFound {
					return &kbsRows{cols: []string{"owner_id"}}, nil
				}
				return &kbsRows{cols: []string{"owner_id", "operation", "request_key", "request_hash", "document_id", "version_id", "created_at"}, data: [][]driver.Value{{"u1", "text", "k1", "otherhash", "d1", "v1", now}}}, nil
			default:
				return &kbsRows{}, nil
			}
		},
	}
	kbsMu.Unlock()
	t.Cleanup(func() { kbsMu.Lock(); delete(kbsHs, t.Name()); kbsMu.Unlock() })

	sqlDB, _ := sql.Open("kb_svc_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	store := newTestMemStorage(t)
	_ = store.PutBytes(context.Background(), "knowledge/test.txt", []byte("hello kb"), "text/plain")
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
	pkbm := kbrepository.NewProjectKnowledgeBaseRepository(db)
	pm := projrepository.NewProjectRepository(db)

	kbSvc := NewKnowledgeService(db, bm, pkbm, pm, accSvc)
	docSvc := NewKnowledgeDocumentService(db, bm, dm, vm, sm, jm, rm, accSvc, store)
	searchSvc := NewKnowledgeSearchService(bm, cm, accSvc, nil, nil, kbpipe.NewChineseTokenizer(), 0.35, config.RerankProperties{CandidateLimit: 10})

	// KnowledgeService CRUD & Project Binding
	if _, err := kbSvc.CreateBase("u1", nil); err == nil {
		t.Fatal("expected name invalid")
	}
	if _, err := kbSvc.CreateBase("u1", &kbmodel.KnowledgeBaseRequest{Name: "KB", VisibilityScope: "bad"}); err == nil {
		t.Fatal("expected visibility_scope_invalid")
	}
	if res, err := kbSvc.CreateBase("u1", &kbmodel.KnowledgeBaseRequest{Name: "KB"}); err != nil || res.Name != "KB" {
		t.Fatalf("CreateBase failed: %+v %v", res, err)
	}
	if res, err := kbSvc.ListBases("u1", 1, 10, "", ""); err != nil || len(res.Items) != 1 {
		t.Fatalf("ListBases failed: %+v %v", res, err)
	}
	if res, err := kbSvc.GetBase("u1", "kb1"); err != nil || res.ID != "kb1" {
		t.Fatalf("GetBase failed: %v", err)
	}
	newName, newDesc := "KB Updated", "Desc"
	if res, err := kbSvc.UpdateBase("u1", "kb1", &kbmodel.KnowledgeBasePatchRequest{Name: &newName, Description: &newDesc}); err != nil || res.Name != "KB Updated" {
		t.Fatalf("UpdateBase failed: %v", err)
	}
	if err := kbSvc.DeleteBase("u1", "kb1"); err != nil {
		t.Fatalf("DeleteBase failed: %v", err)
	}
	if list, err := kbSvc.ListProjectBases("u1", "p1"); err != nil || len(list) != 1 {
		t.Fatalf("ListProjectBases failed: %+v %v", list, err)
	}
	if err := kbSvc.BindProjectBase("u1", "p1", "kb1"); err != nil {
		t.Fatalf("BindProjectBase failed: %v", err)
	}
	if err := kbSvc.UnbindProjectBase("u1", "p1", "kb1"); err != nil {
		t.Fatalf("UnbindProjectBase failed: %v", err)
	}

	// KnowledgeDocumentService
	if _, err := docSvc.ImportText(context.Background(), "u1", "kb1", "", nil); err == nil {
		t.Fatal("expected invalid doc")
	}
	if res, err := docSvc.ImportText(context.Background(), "u1", "kb1", "k1", &kbmodel.KnowledgeTextRequest{Title: "T", Text: "Body"}); err != nil || res.State != "queued" {
		t.Fatalf("ImportText failed: %+v %v", res, err)
	}
	reqFound = true
	if _, err := docSvc.ImportText(context.Background(), "u1", "kb1", "k1", &kbmodel.KnowledgeTextRequest{Title: "T", Text: "Body"}); err == nil {
		t.Fatal("expected idempotency conflict")
	}
	reqFound = false
	if _, err := docSvc.ImportUpload(context.Background(), "u1", "kb1", "", "a.txt", "text/plain", nil); err == nil {
		t.Fatal("expected empty upload error")
	}
	if res, err := docSvc.ImportUpload(context.Background(), "u1", "kb1", "k2", "a.txt", "text/plain", []byte("hello")); err != nil || res.State != "queued" {
		t.Fatalf("ImportUpload failed: %+v %v", res, err)
	}
	if res, err := docSvc.ReplaceText(context.Background(), "u1", "kb1", "d1", "k3", &kbmodel.KnowledgeTextRequest{Text: "New body"}); err != nil || res.State != "queued" {
		t.Fatalf("ReplaceText failed: %+v %v", res, err)
	}
	if res, err := docSvc.ReplaceUpload(context.Background(), "u1", "kb1", "d1", "k4", "b.txt", "text/plain", []byte("new file")); err != nil || res.State != "queued" {
		t.Fatalf("ReplaceUpload failed: %+v %v", res, err)
	}
	if res, err := docSvc.ListDocuments("u1", "kb1", 1, 10); err != nil || len(res.Items) != 1 {
		t.Fatalf("ListDocuments failed: %v", err)
	}
	if res, err := docSvc.GetDocument("u1", "kb1", "d1"); err != nil || res.ID != "d1" {
		t.Fatalf("GetDocument failed: %v", err)
	}
	if res, err := docSvc.ListVersions("u1", "kb1", "d1"); err != nil || len(res) != 1 {
		t.Fatalf("ListVersions failed: %v", err)
	}
	if _, err := docSvc.RetryVersion("u1", "kb1", "d1", "v1"); err == nil {
		t.Fatal("expected not retryable for ready version")
	}
	verState = "failed"
	if res, err := docSvc.RetryVersion("u1", "kb1", "d1", "v1"); err != nil || res.State != "queued" {
		t.Fatalf("RetryVersion failed: %+v %v", res, err)
	}
	verState = "ready"
	if res, err := docSvc.RenameDocument("u1", "kb1", "d1", "New Title"); err != nil || res.ID != "d1" {
		t.Fatalf("RenameDocument failed: %v", err)
	}
	if _, err := docSvc.RenameDocument("u1", "kb1", "d1", "   "); err == nil {
		t.Fatal("expected invalid title")
	}
	fn, mt, rc, err := docSvc.OpenSourceDownload(context.Background(), "u1", "kb1", "d1")
	if err != nil || fn != "test.txt" || mt != "text/plain" {
		t.Fatalf("OpenSourceDownload failed: %q %q %v", fn, mt, err)
	}
	_ = rc.Close()
	fn, mt, rc, err = docSvc.OpenVersionSourceDownload(context.Background(), "u1", "kb1", "d1", "v1")
	if err != nil || fn != "test.txt" {
		t.Fatalf("OpenVersionSourceDownload failed: %v", err)
	}
	_ = rc.Close()
	if err := docSvc.DeleteDocument("u1", "kb1", "d1"); err != nil {
		t.Fatalf("DeleteDocument failed: %v", err)
	}

	// KnowledgeSearchService
	if _, err := searchSvc.Search(context.Background(), "u1", "   ", nil, 5); err == nil {
		t.Fatal("expected query invalid")
	}
	if res, err := searchSvc.Search(context.Background(), "u1", "Go", []string{}, 5); err != nil || len(res.Hits) != 0 {
		t.Fatalf("explicit empty baseIDs should return 0 hits")
	}
	if res, err := searchSvc.Search(context.Background(), "u1", "Go search", nil, 100); err != nil || len(res.Hits) != 1 {
		t.Fatalf("Search failed: %+v %v", res, err)
	}
	if res, err := searchSvc.Search(context.Background(), "u1", "Go", []string{"kb1"}, 0); err != nil || len(res.Hits) != 1 {
		t.Fatalf("Search specific base failed: %+v %v", res, err)
	}
	if hit, err := searchSvc.GetChunk("u1", "kb1", "c1"); err != nil || hit.ChunkID != "c1" {
		t.Fatalf("GetChunk failed: %+v %v", hit, err)
	}
	if formatVectorLiteral([]float32{0.5, 1.5}) != "[0.5,1.5]" {
		t.Fatal("formatVectorLiteral mismatch")
	}
}
