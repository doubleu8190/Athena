package worker

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"io"
	"net/http"
	"reflect"
	"strings"
	"testing"
	"time"
	"unsafe"

	accrepository "athena-golang/src/access/repository"
	accservice "athena-golang/src/access/service"
	"athena-golang/src/config"
	kbclient "athena-golang/src/knowledge/client"
	kbentity "athena-golang/src/knowledge/entity"
	kbrepository "athena-golang/src/knowledge/repository"
	kbpipe "athena-golang/src/knowledge/pipeline"
	kbservice "athena-golang/src/knowledge/service"
	orgrepository "athena-golang/src/org/repository"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type kbwFinalRT func(*http.Request) (*http.Response, error)

func (f kbwFinalRT) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func newMockEmbedClientForWorker(rt http.RoundTripper) *kbclient.RemoteEmbeddingClient {
	c := kbclient.NewRemoteEmbeddingClient(config.EmbeddingProperties{
		BaseURL:    "https://embed.local/v1",
		Model:      "text-embed-3",
		Dimensions: 2,
		BatchSize:  8,
	})
	v := reflect.ValueOf(c).Elem().FieldByName("httpClient")
	*(**http.Client)(unsafe.Pointer(v.UnsafeAddr())) = &http.Client{Transport: rt}
	return c
}

func TestKnowledgeWorkerFinalBranches(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	docFound := true
	srcFound := true
	pendingVer := "v1"
	srcFilename := "w.md"
	srcKey := "knowledge/w.md"
	var sourceID any = "src1"
	var sourceText any = nil

	kbwOnce.Do(func() { sql.Register("kb_worker_mock_pg", &kbwDrv{}) })
	kbwMu.Lock()
	kbwHs[t.Name()] = &kbwH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "knowledge_document_versions"):
				return &kbwRows{cols: []string{"id", "document_id", "owner_id", "source_id", "source_text", "state", "created_at"}, data: [][]driver.Value{{"v1", "d1", "u1", sourceID, sourceText, "processing", now}}}, nil
			case strings.Contains(ql, "knowledge_documents"):
				if !docFound {
					return &kbwRows{cols: []string{"id"}}, nil
				}
				return &kbwRows{cols: []string{"id", "owner_id", "knowledge_base_id", "title", "pending_version_id", "created_at", "updated_at"}, data: [][]driver.Value{{"d1", "u1", "kb1", "Doc Title", pendingVer, now, now}}}, nil
			case strings.Contains(ql, "knowledge_sources"):
				if !srcFound {
					return &kbwRows{cols: []string{"id"}}, nil
				}
				return &kbwRows{cols: []string{"id", "owner_id", "storage_key", "filename", "media_type", "created_at"}, data: [][]driver.Value{{"src1", "u1", srcKey, srcFilename, "text/markdown", now}}}, nil
			case strings.Contains(ql, "knowledge_jobs"):
				return &kbwRows{cols: []string{"id", "owner_id", "kind", "target_id", "state", "attempt", "fencing_token", "next_attempt_at", "created_at", "updated_at"}, data: [][]driver.Value{{"j1", "u1", "index", "v1", "processing", int64(1), int64(1), now, now, now}}}, nil
			default:
				return &kbwRows{cols: []string{"id"}}, nil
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
	_ = store.PutBytes(context.Background(), "knowledge/bad.docx", []byte("not-a-zip"), "application/vnd.openxmlformats-officedocument.wordprocessingml.document")

	embedStatus := 200
	embCli := newMockEmbedClientForWorker(kbwFinalRT(func(*http.Request) (*http.Response, error) {
		if embedStatus != 200 {
			return &http.Response{StatusCode: embedStatus, Header: http.Header{}, Body: io.NopCloser(strings.NewReader("err"))}, nil
		}
		return &http.Response{
			StatusCode: 200,
			Header:     http.Header{"Content-Type": []string{"application/json"}},
			Body:       io.NopCloser(strings.NewReader(`{"data":[{"index":0,"embedding":[0.1,0.2]}]}`)),
		}, nil
	}))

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
		embCli,
	)

	// 1. Happy path with embedding client
	j1 := &kbentity.KnowledgeJobEntity{ID: "j1", TargetID: "v1", State: "processing", Attempt: 1, FencingToken: 1}
	sched.processJob(context.Background(), j1)
	if j1.State != "done" {
		t.Fatalf("expected done with embeddings, got %+v", j1)
	}

	// 2. Embedding error with Attempt < 3 -> retry
	embedStatus = 500
	j2 := &kbentity.KnowledgeJobEntity{ID: "j1", TargetID: "v1", State: "processing", Attempt: 1, FencingToken: 1}
	sched.processJob(context.Background(), j2)
	if j2.State != "retry" {
		t.Fatalf("expected retry, got %+v", j2)
	}

	// 3. Embedding error with Attempt >= 3 -> failed
	j3 := &kbentity.KnowledgeJobEntity{ID: "j1", TargetID: "v1", State: "processing", Attempt: 3, FencingToken: 1}
	sched.processJob(context.Background(), j3)
	if j3.State != "failed" {
		t.Fatalf("expected failed on attempt 3, got %+v", j3)
	}
	embedStatus = 200

	// 4. Version no longer pending -> finishJob marks failed
	pendingVer = "v_other"
	j4 := &kbentity.KnowledgeJobEntity{ID: "j1", TargetID: "v1", State: "processing", Attempt: 1, FencingToken: 1}
	sched.processJob(context.Background(), j4)
	if j4.State != "failed" {
		t.Fatalf("expected failed when no longer pending, got %+v", j4)
	}
	pendingVer = "v1"

	// 5. Parse failure (corrupt docx)
	srcFilename = "bad.docx"
	srcKey = "knowledge/bad.docx"
	j5 := &kbentity.KnowledgeJobEntity{ID: "j1", TargetID: "v1", State: "processing", Attempt: 1, FencingToken: 1}
	sched.processJob(context.Background(), j5)
	if j5.State != "failed" {
		t.Fatalf("expected failed on corrupt docx, got %+v", j5)
	}

	// 6. Storage missing file -> file_storage_unavailable
	srcKey = "knowledge/missing.md"
	srcFilename = "missing.md"
	j6 := &kbentity.KnowledgeJobEntity{ID: "j1", TargetID: "v1", State: "processing", Attempt: 1, FencingToken: 1}
	sched.processJob(context.Background(), j6)
	if j6.State != "failed" {
		t.Fatalf("expected failed on missing storage object, got %+v", j6)
	}

	// 7. Source missing in DB -> knowledge_source_not_found
	srcFound = false
	j7 := &kbentity.KnowledgeJobEntity{ID: "j1", TargetID: "v1", State: "processing", Attempt: 1, FencingToken: 1}
	sched.processJob(context.Background(), j7)
	if j7.State != "failed" {
		t.Fatalf("expected failed on missing source, got %+v", j7)
	}
	srcFound = true

	// 8. Doc missing in DB -> knowledge_document_not_found
	docFound = false
	j8 := &kbentity.KnowledgeJobEntity{ID: "j1", TargetID: "v1", State: "processing", Attempt: 1, FencingToken: 1}
	sched.processJob(context.Background(), j8)
	if j8.State != "failed" {
		t.Fatalf("expected failed on missing doc, got %+v", j8)
	}

	// 9. KnowledgeSearchHookImpl error propagation
	accSvc := accservice.NewAccessPolicyService(db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db), accrepository.NewResourceVisibilityGrantRepository(db))
	searchSvc := kbservice.NewKnowledgeSearchService(kbrepository.NewKnowledgeBaseRepository(db), kbrepository.NewKnowledgeChunkRepository(db), accSvc, nil, nil, kbpipe.NewChineseTokenizer(), 0.35, config.RerankProperties{})
	hook := NewKnowledgeSearchHookImpl(searchSvc)
	if _, err := hook.Search(context.Background(), "u1", "   ", nil, 5); err == nil {
		t.Fatal("expected error for blank query")
	}
}
