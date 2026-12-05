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

	"athena-golang/src/config"
	kbclient "athena-golang/src/knowledge/client"
	kbentity "athena-golang/src/knowledge/entity"
	kbrepository "athena-golang/src/knowledge/repository"
	kbpipe "athena-golang/src/knowledge/pipeline"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type kbwRT func(*http.Request) (*http.Response, error)

func (f kbwRT) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestKnowledgeWorkerEmbeddingRetryAndStaleVersion(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	var pendingID any = "v1"

	kbwOnce.Do(func() { sql.Register("kb_worker_mock_pg", &kbwDrv{}) })
	kbwMu.Lock()
	kbwHs[t.Name()] = &kbwH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "knowledge_document_versions"):
				return &kbwRows{cols: []string{"id", "document_id", "owner_id", "source_text", "state", "created_at"}, data: [][]driver.Value{{"v1", "d1", "u1", "# Title\nHello vector chunk", "processing", now}}}, nil
			case strings.Contains(ql, "knowledge_documents"):
				return &kbwRows{cols: []string{"id", "owner_id", "knowledge_base_id", "title", "pending_version_id", "created_at", "updated_at"}, data: [][]driver.Value{{"d1", "u1", "kb1", "Doc", pendingID, now, now}}}, nil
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

	emb := kbclient.NewRemoteEmbeddingClient(config.EmbeddingProperties{BaseURL: "https://emb.local/v1", Model: "bge-m3", Dimensions: 2, TimeoutSeconds: 5})
	embStatus := 200
	v := reflect.ValueOf(emb).Elem().FieldByName("httpClient")
	cli := &http.Client{Transport: kbwRT(func(*http.Request) (*http.Response, error) {
		if embStatus != 200 {
			return &http.Response{StatusCode: embStatus, Body: io.NopCloser(strings.NewReader("err"))}, nil
		}
		return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(`{"data":[{"index":0,"embedding":[0.1,0.2]}]}`))}, nil
	})}
	reflect.NewAt(v.Type(), unsafe.Pointer(v.UnsafeAddr())).Elem().Set(reflect.ValueOf(cli))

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
		emb,
	)

	// 1. Success with embedding vectors
	j1 := &kbentity.KnowledgeJobEntity{ID: "j1", TargetID: "v1", State: "processing", Attempt: 1, FencingToken: 1}
	sched.processJob(context.Background(), j1)
	if j1.State != "done" {
		t.Fatalf("expected done, got %s", j1.State)
	}

	// 2. Embedding failure with attempt < 3 -> scheduled for retry
	embStatus = 500
	j2 := &kbentity.KnowledgeJobEntity{ID: "j1", TargetID: "v1", State: "processing", Attempt: 1, FencingToken: 1}
	sched.processJob(context.Background(), j2)
	if j2.State != "retry" {
		t.Fatalf("expected retry, got %s", j2.State)
	}

	// 3. Embedding failure with attempt == 3 -> failed
	j3 := &kbentity.KnowledgeJobEntity{ID: "j1", TargetID: "v1", State: "processing", Attempt: 3, FencingToken: 1}
	sched.processJob(context.Background(), j3)
	if j3.State != "failed" {
		t.Fatalf("expected failed, got %s", j3.State)
	}

	// 4. Stale pending_version_id -> knowledge_version_no_longer_pending
	embStatus = 200
	pendingID = "other_ver"
	j4 := &kbentity.KnowledgeJobEntity{ID: "j1", TargetID: "v1", State: "processing", Attempt: 1, FencingToken: 1}
	sched.processJob(context.Background(), j4)
	if j4.State != "failed" || j4.ErrorCode == nil || *j4.ErrorCode != "knowledge_version_no_longer_pending" {
		t.Fatalf("expected stale version error, got %+v", j4)
	}
}
