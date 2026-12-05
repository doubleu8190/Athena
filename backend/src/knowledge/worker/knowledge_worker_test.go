package worker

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
	kbentity "athena-golang/src/knowledge/entity"
	kbrepository "athena-golang/src/knowledge/repository"
	kbpipe "athena-golang/src/knowledge/pipeline"
	kbservice "athena-golang/src/knowledge/service"
	orgrepository "athena-golang/src/org/repository"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type kbwRes struct{ n int64 }

func (r kbwRes) LastInsertId() (int64, error) { return 0, nil }
func (r kbwRes) RowsAffected() (int64, error) { return r.n, nil }

type kbwRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *kbwRows) Columns() []string { return r.cols }
func (r *kbwRows) Close() error      { return nil }
func (r *kbwRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type kbwH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	kbwOnce sync.Once
	kbwMu   sync.Mutex
	kbwHs   = map[string]*kbwH{}
)

type kbwDrv struct{}

func (d *kbwDrv) Open(dsn string) (driver.Conn, error) {
	kbwMu.Lock()
	h := kbwHs[dsn]
	kbwMu.Unlock()
	return &kbwConn{h: h}, nil
}

type kbwConn struct{ h *kbwH }

func (c *kbwConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *kbwConn) Close() error                        { return nil }
func (c *kbwConn) Begin() (driver.Tx, error)           { return &kbwTx{}, nil }
func (c *kbwConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &kbwTx{}, nil
}
func (c *kbwConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return kbwRes{n: 1}, nil
}
func (c *kbwConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &kbwRows{}, nil
}

type kbwTx struct{}

func (t *kbwTx) Commit() error   { return nil }
func (t *kbwTx) Rollback() error { return nil }

func TestKnowledgeWorkerAndHook(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	var sourceID any = "src1"
	var sourceText any = nil
	verFound := true

	kbwOnce.Do(func() { sql.Register("kb_worker_mock_pg", &kbwDrv{}) })
	kbwMu.Lock()
	kbwHs[t.Name()] = &kbwH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, `from "users"`):
				return &kbwRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"u1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, "knowledge_bases"):
				return &kbwRows{cols: []string{"id", "owner_id", "name", "visibility_scope", "created_at", "updated_at"}, data: [][]driver.Value{{"kb1", "u1", "KB", "personal", now, now}}}, nil
			case strings.Contains(ql, "knowledge_chunks"):
				return &kbwRows{cols: []string{"id", "knowledge_base_id", "document_id", "document_title", "version_id", "chunk_index", "content", "locator", "score"}, data: [][]driver.Value{{"c1", "kb1", "d1", "Doc", "v1", int64(1), "Hello Go", `{"chunk_index":1}`, float64(0.8)}}}, nil
			case strings.Contains(ql, "knowledge_document_versions"):
				if !verFound {
					return &kbwRows{cols: []string{"id"}}, nil
				}
				return &kbwRows{cols: []string{"id", "document_id", "owner_id", "source_id", "source_text", "state", "created_at"}, data: [][]driver.Value{{"v1", "d1", "u1", sourceID, sourceText, "processing", now}}}, nil
			case strings.Contains(ql, "knowledge_documents"):
				return &kbwRows{cols: []string{"id", "owner_id", "knowledge_base_id", "title", "pending_version_id", "created_at", "updated_at"}, data: [][]driver.Value{{"d1", "u1", "kb1", "Doc Title", "v1", now, now}}}, nil
			case strings.Contains(ql, "knowledge_sources"):
				return &kbwRows{cols: []string{"id", "owner_id", "storage_key", "filename", "media_type", "created_at"}, data: [][]driver.Value{{"src1", "u1", "knowledge/w.md", "w.md", "text/markdown", now}}}, nil
			case strings.Contains(ql, "knowledge_jobs"):
				return &kbwRows{cols: []string{"id", "owner_id", "kind", "target_id", "state", "attempt", "fencing_token", "next_attempt_at", "created_at", "updated_at"}, data: [][]driver.Value{{"j1", "u1", "index", "v1", "processing", int64(1), int64(1), now, now, now}}}, nil
			default:
				return &kbwRows{}, nil
			}
		},
	}
	kbwMu.Unlock()
	t.Cleanup(func() { kbwMu.Lock(); delete(kbwHs, t.Name()); kbwMu.Unlock() })

	sqlDB, _ := sql.Open("kb_worker_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	store := newTestMemStorage(t)
	_ = store.PutBytes(context.Background(), "knowledge/w.md", []byte("# Heading\nHello worker content"), "text/markdown")

	accSvc := accservice.NewAccessPolicyService(
		db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db),
		accrepository.NewResourceVisibilityGrantRepository(db),
	)
	searchSvc := kbservice.NewKnowledgeSearchService(
		kbrepository.NewKnowledgeBaseRepository(db), kbrepository.NewKnowledgeChunkRepository(db),
		accSvc, nil, nil, kbpipe.NewChineseTokenizer(), 0.35, config.RerankProperties{},
	)
	hook := NewKnowledgeSearchHookImpl(searchSvc)
	res, err := hook.Search(context.Background(), "u1", "Hello", []string{"kb1"}, 5)
	if err != nil || res["hits"] == nil {
		t.Fatalf("hook Search failed: %+v %v", res, err)
	}

	sched := NewKnowledgeWorkerScheduler(
		kbrepository.NewKnowledgeJobRepository(db),
		kbrepository.NewKnowledgeDocumentVersionRepository(db),
		kbrepository.NewKnowledgeDocumentRepository(db),
		kbrepository.NewKnowledgeSourceRepository(db),
		kbrepository.NewKnowledgeChunkRepository(db),
		store,
		kbpipe.NewDocumentParserService(),
		kbpipe.NewTextChunker(500, 50),
		kbpipe.NewChineseTokenizer(),
		nil,
	)

	job := &kbentity.KnowledgeJobEntity{ID: "j1", TargetID: "v1", State: "processing", Attempt: 1, FencingToken: 1}
	// Source file path
	sched.processClaim(context.Background(), job)
	if job.State != "done" {
		t.Fatalf("expected job done, got %q (err=%v)", job.State, job.ErrorCode)
	}

	// SourceText path
	sourceID = nil
	sourceText = "# Sec\nInline text content"
	job2 := &kbentity.KnowledgeJobEntity{ID: "j1", TargetID: "v1", State: "processing", Attempt: 1, FencingToken: 1}
	sched.processJob(context.Background(), job2)
	if job2.State != "done" {
		t.Fatalf("expected job2 done, got %q", job2.State)
	}

	// Empty text -> failJob("document_text_empty")
	sourceText = "   "
	job3 := &kbentity.KnowledgeJobEntity{ID: "j1", TargetID: "v1", State: "processing", Attempt: 1, FencingToken: 1}
	sched.processJob(context.Background(), job3)
	if job3.State != "failed" || job3.ErrorCode == nil || *job3.ErrorCode != "document_text_empty" {
		t.Fatalf("expected document_text_empty, got %+v", job3)
	}

	// Missing source -> failJob("knowledge_source_not_found")
	sourceText = nil
	job4 := &kbentity.KnowledgeJobEntity{ID: "j1", TargetID: "v1", State: "processing", Attempt: 1, FencingToken: 1}
	sched.processJob(context.Background(), job4)
	if job4.State != "failed" {
		t.Fatalf("expected failed")
	}

	// Missing version -> failJob("knowledge_version_not_found")
	verFound = false
	job5 := &kbentity.KnowledgeJobEntity{ID: "j1", TargetID: "v1", State: "processing", Attempt: 1, FencingToken: 1}
	sched.processJob(context.Background(), job5)
	if job5.State != "failed" {
		t.Fatalf("expected failed")
	}

	// Run with immediately canceled context
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	sched.Run(ctx, 0)
}
