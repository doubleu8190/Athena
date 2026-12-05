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

type kbRT func(*http.Request) (*http.Response, error)

func (f kbRT) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func setClientTransport(t *testing.T, target any, rt http.RoundTripper) {
	t.Helper()
	v := reflect.ValueOf(target).Elem().FieldByName("httpClient")
	cli := &http.Client{Transport: rt}
	reflect.NewAt(v.Type(), unsafe.Pointer(v.UnsafeAddr())).Elem().Set(reflect.ValueOf(cli))
}

func TestKnowledgeSearchVectorRerankAndGrants(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	var pendingVer any = nil

	kbsOnce.Do(func() { sql.Register("kb_svc_mock_pg", &kbsDrv{}) })
	kbsMu.Lock()
	kbsHs[t.Name()] = &kbsH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, `from "users"`):
				return &kbsRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"u1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "departments"`):
				return &kbsRows{cols: []string{"id", "name", "status"}, data: [][]driver.Value{{"d1", "Eng", "active"}}}, nil
			case strings.Contains(ql, "knowledge_bases"):
				return &kbsRows{cols: []string{"id", "owner_id", "name", "visibility_scope", "owner_department_id", "created_at", "updated_at"}, data: [][]driver.Value{{"kb1", "u1", "Dept KB", "department", "d1", now, now}}}, nil
			case strings.Contains(ql, "knowledge_documents"):
				return &kbsRows{cols: []string{"id", "owner_id", "knowledge_base_id", "title", "pending_version_id", "created_at", "updated_at"}, data: [][]driver.Value{{"doc1", "u1", "kb1", "Doc", pendingVer, now, now}}}, nil
			case strings.Contains(ql, "knowledge_chunks"):
				return &kbsRows{
					cols: []string{"id", "knowledge_base_id", "document_id", "document_title", "version_id", "chunk_index", "content", "locator", "score"},
					data: [][]driver.Value{
						{"c1", "kb1", "doc1", "Doc1", "v1", int64(1), "Chunk one", `{"chunk_index":1}`, float64(0.9)},
						{"c2", "kb1", "doc1", "Doc1", "v1", int64(2), "Chunk two", `{"chunk_index":2}`, float64(0.8)},
					},
				}, nil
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
	accSvc := accservice.NewAccessPolicyService(
		db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db),
		accrepository.NewResourceVisibilityGrantRepository(db),
	)
	bm := kbrepository.NewKnowledgeBaseRepository(db)
	cm := kbrepository.NewKnowledgeChunkRepository(db)
	store := newTestMemStorage(t)

	// CreateBase with department scope & grants + invalid grant
	kbSvc := NewKnowledgeService(db, bm, kbrepository.NewProjectKnowledgeBaseRepository(db), projrepository.NewProjectRepository(db), accSvc)
	deptID := "d1"
	if res, err := kbSvc.CreateBase("u1", &kbmodel.KnowledgeBaseRequest{
		Name: "Dept KB", VisibilityScope: "department", OwnerDepartmentID: &deptID,
		VisibilityGrants: []kbmodel.VisibilityGrantDTO{{TargetType: "department", TargetID: "d1", IncludeSubdepartments: true}},
	}); err != nil || res.VisibilityScope != "department" {
		t.Fatalf("CreateBase department failed: %+v %v", res, err)
	}
	if _, err := kbSvc.CreateBase("u1", &kbmodel.KnowledgeBaseRequest{
		Name: "Bad", VisibilityScope: "department", OwnerDepartmentID: &deptID,
		VisibilityGrants: []kbmodel.VisibilityGrantDTO{{TargetType: "invalid", TargetID: "d1"}},
	}); err == nil {
		t.Fatal("expected visibility_grant_invalid")
	}

	// ReplaceText when pending_version_id is set -> document_update_in_progress
	pendingVer = "v_pending"
	docSvc := NewKnowledgeDocumentService(db, bm, kbrepository.NewKnowledgeDocumentRepository(db), kbrepository.NewKnowledgeDocumentVersionRepository(db), kbrepository.NewKnowledgeSourceRepository(db), kbrepository.NewKnowledgeJobRepository(db), kbrepository.NewKnowledgeRequestRepository(db), accSvc, store)
	if _, err := docSvc.ReplaceText(context.Background(), "u1", "kb1", "doc1", "", &kbmodel.KnowledgeTextRequest{Text: "new"}); err == nil {
		t.Fatal("expected document_update_in_progress")
	}
	if _, err := docSvc.RetryVersion("u1", "kb1", "doc1", "v1"); err == nil {
		t.Fatal("expected document_update_in_progress on retry")
	}
	pendingVer = nil

	// Search with mocked RemoteEmbeddingClient + RemoteRerankClient
	emb := kbclient.NewRemoteEmbeddingClient(config.EmbeddingProperties{BaseURL: "https://emb.local/v1", Model: "bge-m3", Dimensions: 2, TimeoutSeconds: 5})
	setClientTransport(t, emb, kbRT(func(*http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(`{"data":[{"index":0,"embedding":[0.1,0.2]}]}`))}, nil
	}))
	rr := kbclient.NewRemoteRerankClient(config.RerankProperties{BaseURL: "https://rr.local/v1", Model: "bge-reranker", TimeoutSeconds: 5})
	setClientTransport(t, rr, kbRT(func(*http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(`{"results":[{"index":0,"relevance_score":0.95},{"index":1,"relevance_score":0.10},{"index":99,"relevance_score":0.99}]}`))}, nil
	}))
	minScore := 0.5
	searchSvc := NewKnowledgeSearchService(bm, cm, accSvc, emb, rr, kbpipe.NewChineseTokenizer(), 0.35, config.RerankProperties{CandidateLimit: 10, MinScore: &minScore})
	res, err := searchSvc.Search(context.Background(), "u1", "chunk query", []string{"kb1"}, 5)
	if err != nil || len(res.Hits) == 0 || res.Hits[0].Score != 0.95 {
		t.Fatalf("Search vector+rerank failed: %+v %v", res, err)
	}
}
