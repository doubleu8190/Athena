package service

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
	kbrepository "athena-golang/src/knowledge/repository"
	kbmodel "athena-golang/src/knowledge/model"
	kbpipe "athena-golang/src/knowledge/pipeline"
	orgrepository "athena-golang/src/org/repository"
	projrepository "athena-golang/src/project/repository"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type kbsFinalRT func(*http.Request) (*http.Response, error)

func (f kbsFinalRT) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func injectEmbedRT(c *kbclient.RemoteEmbeddingClient, rt http.RoundTripper) {
	v := reflect.ValueOf(c).Elem().FieldByName("httpClient")
	*(**http.Client)(unsafe.Pointer(v.UnsafeAddr())) = &http.Client{Transport: rt}
}

func injectRerankRT(c *kbclient.RemoteRerankClient, rt http.RoundTripper) {
	v := reflect.ValueOf(c).Elem().FieldByName("httpClient")
	*(**http.Client)(unsafe.Pointer(v.UnsafeAddr())) = &http.Client{Transport: rt}
}

func TestKnowledgeServiceFinalSearchAndDocBranches(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	var activeVer any = nil
	var pendingVer any = "v_pend"
	var srcID any = nil
	verFound := true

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
			case strings.Contains(ql, `from "departments"`):
				return &kbsRows{cols: []string{"id", "name", "status"}, data: [][]driver.Value{{"d1", "Eng", "active"}}}, nil
			case strings.Contains(ql, "knowledge_chunks"):
				return &kbsRows{
					cols: []string{"id", "knowledge_base_id", "document_id", "document_title", "version_id", "chunk_index", "content", "locator", "score"},
					data: [][]driver.Value{
						{"c1", "kb1", "d1", "Doc1", "v1", int64(1), "Go search guide", `{"chunk_index":1}`, float64(0.8)},
						{"c2", "kb1", "d1", "Doc1", "v1", int64(2), "Reranked top hit", `{"chunk_index":2}`, float64(0.7)},
					},
				}, nil
			case strings.Contains(ql, "knowledge_bases"):
				return &kbsRows{cols: []string{"id", "owner_id", "name", "visibility_scope", "created_at", "updated_at"}, data: [][]driver.Value{{"kb1", "u1", "KB1", "personal", now, now}}}, nil
			case strings.Contains(ql, "knowledge_documents"):
				return &kbsRows{cols: []string{"id", "owner_id", "knowledge_base_id", "title", "active_version_id", "pending_version_id", "created_at", "updated_at"}, data: [][]driver.Value{{"d1", "u1", "kb1", "Doc1", activeVer, pendingVer, now, now}}}, nil
			case strings.Contains(ql, "knowledge_document_versions"):
				if !verFound {
					return &kbsRows{cols: []string{"id"}}, nil
				}
				return &kbsRows{cols: []string{"id", "document_id", "owner_id", "source_id", "state", "created_at"}, data: [][]driver.Value{{"v1", "d1", "u1", srcID, "failed", now}}}, nil
			default:
				return &kbsRows{cols: []string{"id"}}, nil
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

	// 1. CreateBase with department visibility + grants
	deptID := "d1"
	if res, err := kbSvc.CreateBase("u1", &kbmodel.KnowledgeBaseRequest{
		Name: "DeptKB", VisibilityScope: "department", OwnerDepartmentID: &deptID,
		VisibilityGrants: []kbmodel.VisibilityGrantDTO{{TargetType: "department", TargetID: "d1"}},
	}); err != nil || res.Name != "DeptKB" {
		t.Fatalf("CreateBase dept failed: %+v %v", res, err)
	}

	// 2. ReplaceText when pending_version_id != nil -> conflict
	if _, err := docSvc.ReplaceText(context.Background(), "u1", "kb1", "d1", "rk1", &kbmodel.KnowledgeTextRequest{Text: "New"}); err == nil {
		t.Fatal("expected replace conflict when pending version exists")
	}

	// 3. RetryVersion when pending_version_id != nil & when version not found
	if _, err := docSvc.RetryVersion("u1", "kb1", "d1", "v1"); err == nil {
		t.Fatal("expected retry conflict when another version is pending")
	}
	pendingVer = nil
	verFound = false
	if _, err := docSvc.RetryVersion("u1", "kb1", "d1", "v1"); err == nil {
		t.Fatal("expected version not found on RetryVersion")
	}
	verFound = true

	// 4. OpenSourceDownload when active_version_id == nil & OpenVersionSourceDownload when source_id == nil
	if _, _, _, err := docSvc.OpenSourceDownload(context.Background(), "u1", "kb1", "d1"); err == nil {
		t.Fatal("expected error when active_version_id is nil")
	}
	if _, _, _, err := docSvc.OpenVersionSourceDownload(context.Background(), "u1", "kb1", "d1", "v1"); err == nil {
		t.Fatal("expected error when source_id is nil")
	}

	// 5. KnowledgeSearchService with Embedding + Rerank (happy path + degradation paths)
	embStatus, rerankStatus := 200, 200
	embCli := kbclient.NewRemoteEmbeddingClient(config.EmbeddingProperties{
		BaseURL: "https://embed.local/v1", Model: "embed-1", Dimensions: 2,
	})
	injectEmbedRT(embCli, kbsFinalRT(func(*http.Request) (*http.Response, error) {
		if embStatus != 200 {
			return &http.Response{StatusCode: embStatus, Header: http.Header{}, Body: io.NopCloser(strings.NewReader("err"))}, nil
		}
		return &http.Response{
			StatusCode: 200,
			Header:     http.Header{"Content-Type": []string{"application/json"}},
			Body:       io.NopCloser(strings.NewReader(`{"data":[{"index":0,"embedding":[0.2,0.8]}]}`)),
		}, nil
	}))
	rrCli := kbclient.NewRemoteRerankClient(config.RerankProperties{
		BaseURL: "https://rerank.local/v1", Model: "rerank-1", CandidateLimit: 10,
	})
	injectRerankRT(rrCli, kbsFinalRT(func(*http.Request) (*http.Response, error) {
		if rerankStatus != 200 {
			return &http.Response{StatusCode: rerankStatus, Header: http.Header{}, Body: io.NopCloser(strings.NewReader("err"))}, nil
		}
		return &http.Response{
			StatusCode: 200,
			Header:     http.Header{"Content-Type": []string{"application/json"}},
			Body:       io.NopCloser(strings.NewReader(`{"results":[{"index":1,"relevance_score":0.99},{"index":0,"relevance_score":0.5}]}`)),
		}, nil
	}))
	searchSvc := NewKnowledgeSearchService(bm, cm, accSvc, embCli, rrCli, kbpipe.NewChineseTokenizer(), 0.35, config.RerankProperties{CandidateLimit: 10})

	// Happy path: vector + lexical + rerank
	res, err := searchSvc.Search(context.Background(), "u1", "Go search", []string{"kb1"}, 5)
	if err != nil || len(res.Hits) == 0 {
		t.Fatalf("Search with embed+rerank failed: %+v %v", res, err)
	}
	// Embedding fails -> falls back to lexical + rerank
	embStatus = 500
	if resDeg1, err := searchSvc.Search(context.Background(), "u1", "Go search", []string{"kb1"}, 5); err != nil || len(resDeg1.Hits) == 0 {
		t.Fatalf("expected fallback hits on embed fail: %+v %v", resDeg1, err)
	}
	// Rerank fails -> falls back to fused hits
	embStatus = 200
	rerankStatus = 500
	if resDeg2, err := searchSvc.Search(context.Background(), "u1", "Go search", []string{"kb1"}, 5); err != nil || len(resDeg2.Hits) == 0 {
		t.Fatalf("expected fallback hits on rerank fail: %+v %v", resDeg2, err)
	}
}
