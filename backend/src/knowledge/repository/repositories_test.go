package repository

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

	"athena-golang/src/config/typehandler"
	"athena-golang/src/knowledge/entity"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type kbmRes struct{ n int64 }

func (r kbmRes) LastInsertId() (int64, error) { return 0, nil }
func (r kbmRes) RowsAffected() (int64, error) { return r.n, nil }

type kbmRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *kbmRows) Columns() []string { return r.cols }
func (r *kbmRows) Close() error      { return nil }
func (r *kbmRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type kbmH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	kbmOnce sync.Once
	kbmMu   sync.Mutex
	kbmHs   = map[string]*kbmH{}
)

type kbmDrv struct{}

func (d *kbmDrv) Open(dsn string) (driver.Conn, error) {
	kbmMu.Lock()
	h := kbmHs[dsn]
	kbmMu.Unlock()
	return &kbmConn{h: h}, nil
}

type kbmConn struct{ h *kbmH }

func (c *kbmConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *kbmConn) Close() error                        { return nil }
func (c *kbmConn) Begin() (driver.Tx, error)           { return &kbmTx{}, nil }
func (c *kbmConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &kbmTx{}, nil
}
func (c *kbmConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return kbmRes{n: 1}, nil
}
func (c *kbmConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &kbmRows{}, nil
}

type kbmTx struct{}

func (t *kbmTx) Commit() error   { return nil }
func (t *kbmTx) Rollback() error { return nil }

func TestKnowledgeRepositories(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	found := true

	kbmOnce.Do(func() { sql.Register("kb_repository_mock_pg", &kbmDrv{}) })
	kbmMu.Lock()
	kbmHs[t.Name()] = &kbmH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "count(*)"):
				return &kbmRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, "project_knowledge_bases"):
				return &kbmRows{cols: []string{"knowledge_base_id"}, data: [][]driver.Value{{"kb1"}}}, nil
			case strings.Contains(ql, "knowledge_chunks"):
				if !found {
					return &kbmRows{cols: []string{"id"}}, nil
				}
				return &kbmRows{
					cols: []string{"id", "knowledge_base_id", "document_id", "document_title", "version_id", "chunk_index", "content", "locator", "score"},
					data: [][]driver.Value{{"c1", "kb1", "d1", "Doc", "v1", int64(1), "hello", `{"chunk_index":1}`, float64(0.9)}},
				}, nil
			case strings.Contains(ql, "knowledge_bases"):
				if !found {
					return &kbmRows{cols: []string{"id"}}, nil
				}
				return &kbmRows{cols: []string{"id", "owner_id", "name", "visibility_scope", "created_at", "updated_at"}, data: [][]driver.Value{{"kb1", "u1", "KB", "personal", now, now}}}, nil
			case strings.Contains(ql, "knowledge_documents"):
				if !found {
					return &kbmRows{cols: []string{"id"}}, nil
				}
				return &kbmRows{cols: []string{"id", "owner_id", "knowledge_base_id", "title", "created_at", "updated_at"}, data: [][]driver.Value{{"d1", "u1", "kb1", "Doc", now, now}}}, nil
			case strings.Contains(ql, "knowledge_document_versions"):
				if !found {
					return &kbmRows{cols: []string{"id"}}, nil
				}
				return &kbmRows{cols: []string{"id", "document_id", "owner_id", "state", "created_at"}, data: [][]driver.Value{{"v1", "d1", "u1", "ready", now}}}, nil
			case strings.Contains(ql, "knowledge_sources"):
				if !found {
					return &kbmRows{cols: []string{"id"}}, nil
				}
				return &kbmRows{cols: []string{"id", "owner_id", "storage_key", "filename", "media_type", "created_at"}, data: [][]driver.Value{{"s1", "u1", "k", "a.txt", "text/plain", now}}}, nil
			case strings.Contains(ql, "knowledge_jobs"):
				if !found {
					return &kbmRows{cols: []string{"id"}}, nil
				}
				return &kbmRows{cols: []string{"id", "owner_id", "kind", "target_id", "state", "attempt", "fencing_token", "next_attempt_at", "created_at", "updated_at"}, data: [][]driver.Value{{"j1", "u1", "index", "v1", "queued", int64(0), int64(0), now, now, now}}}, nil
			case strings.Contains(ql, "knowledge_requests"):
				if !found {
					return &kbmRows{cols: []string{"owner_id"}}, nil
				}
				return &kbmRows{cols: []string{"owner_id", "operation", "request_key", "request_hash", "document_id", "version_id", "created_at"}, data: [][]driver.Value{{"u1", "text", "k1", "h", "d1", "v1", now}}}, nil
			default:
				return &kbmRows{}, nil
			}
		},
	}
	kbmMu.Unlock()
	t.Cleanup(func() { kbmMu.Lock(); delete(kbmHs, t.Name()); kbmMu.Unlock() })

	sqlDB, _ := sql.Open("kb_repository_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	bm := NewKnowledgeBaseRepository(db).WithDB(db)
	_ = bm.Insert(&entity.KnowledgeBaseEntity{ID: "kb1", OwnerID: "u1", Name: "KB", VisibilityScope: "personal", CreatedAt: now, UpdatedAt: now})
	_ = bm.UpdateByID(&entity.KnowledgeBaseEntity{ID: "kb1", OwnerID: "u1", Name: "KB", VisibilityScope: "personal", CreatedAt: now, UpdatedAt: now})
	if r, err := bm.SelectByID("kb1"); err != nil || r == nil {
		t.Fatal(err)
	}
	if r, err := bm.SelectByIDForUpdate("kb1"); err != nil || r == nil {
		t.Fatal(err)
	}
	if rs, err := bm.ListActive("personal", "d1"); err != nil || len(rs) != 1 {
		t.Fatal(err)
	}
	if rs, err := bm.ListActiveByIDs(nil); err != nil || rs != nil {
		t.Fatal("expected nil")
	}
	if rs, err := bm.ListActiveByIDs([]string{"kb1"}); err != nil || len(rs) != 1 {
		t.Fatal(err)
	}

	dm := NewKnowledgeDocumentRepository(db).WithDB(db)
	_ = dm.Insert(&entity.KnowledgeDocumentEntity{ID: "d1", OwnerID: "u1", KnowledgeBaseID: "kb1", Title: "T", CreatedAt: now, UpdatedAt: now})
	_ = dm.UpdateByID(&entity.KnowledgeDocumentEntity{ID: "d1", OwnerID: "u1", KnowledgeBaseID: "kb1", Title: "T", CreatedAt: now, UpdatedAt: now})
	if r, err := dm.SelectByIDAndBase("d1", "kb1"); err != nil || r == nil {
		t.Fatal(err)
	}
	if r, err := dm.LockActiveByID("d1"); err != nil || r == nil {
		t.Fatal(err)
	}
	if rs, tot, err := dm.ListByBasePaged("kb1", 1, 10); err != nil || len(rs) != 1 || tot != 1 {
		t.Fatal(err)
	}

	vm := NewKnowledgeDocumentVersionRepository(db).WithDB(db)
	_ = vm.Insert(&entity.KnowledgeDocumentVersionEntity{ID: "v1", DocumentID: "d1", OwnerID: "u1", State: "queued", CreatedAt: now})
	_ = vm.UpdateByID(&entity.KnowledgeDocumentVersionEntity{ID: "v1", DocumentID: "d1", OwnerID: "u1", State: "ready", CreatedAt: now})
	if r, err := vm.SelectByID("v1"); err != nil || r == nil {
		t.Fatal(err)
	}
	if rs, err := vm.ListByDocumentID("d1"); err != nil || len(rs) != 1 {
		t.Fatal(err)
	}
	if mp, err := vm.SelectByIDs(nil); err != nil || len(mp) != 0 {
		t.Fatal(err)
	}
	if mp, err := vm.SelectByIDs([]string{"v1"}); err != nil || len(mp) != 1 {
		t.Fatal(err)
	}

	sm := NewKnowledgeSourceRepository(db).WithDB(db)
	_ = sm.Insert(&entity.KnowledgeSourceEntity{ID: "s1", OwnerID: "u1", StorageKey: "k", Filename: "a.txt", MediaType: "text/plain", CreatedAt: now})
	if r, err := sm.SelectByID("s1"); err != nil || r == nil {
		t.Fatal(err)
	}

	cm := NewKnowledgeChunkRepository(db).WithDB(db)
	if err := cm.InsertBatch(nil); err != nil {
		t.Fatal(err)
	}
	if err := cm.InsertBatch([]ChunkInsertRow{{
		Entity:       entity.KnowledgeChunkEntity{ID: "c1", DocumentID: "d1", VersionID: "v1", Ordinal: 1, Content: "hi", Locator: typehandler.JSONMap{"chunk_index": 1}, Embedding: typehandler.NewPgVector([]float32{0.1, 0.2})},
		SearchTokens: "hi",
	}}); err != nil {
		t.Fatal(err)
	}
	if err := cm.DeleteByVersionID("v1"); err != nil {
		t.Fatal(err)
	}
	if r, err := cm.SelectByIDAndBase("c1", "kb1"); err != nil || r == nil {
		t.Fatal(err)
	}
	if rs, err := cm.SearchFullText(nil, "", 5); err != nil || rs != nil {
		t.Fatal(err)
	}
	if rs, err := cm.SearchFullText([]string{"kb1"}, "hello", 5); err != nil || len(rs) != 1 {
		t.Fatal(err)
	}
	if rs, err := cm.SearchVector(nil, "", "", 5); err != nil || rs != nil {
		t.Fatal(err)
	}
	if rs, err := cm.SearchVector([]string{"kb1"}, "[0.1,0.2]", "p1", 5); err != nil || len(rs) != 1 {
		t.Fatal(err)
	}

	jm := NewKnowledgeJobRepository(db).WithDB(db)
	job := &entity.KnowledgeJobEntity{ID: "j1", OwnerID: "u1", Kind: "index", TargetID: "v1", State: "queued", NextAttemptAt: now, CreatedAt: now, UpdatedAt: now}
	_ = jm.Insert(job)
	_ = jm.UpdateByID(job)
	called := false
	if err := jm.WithClaim(job, func(*gorm.DB) error { called = true; return nil }); err != nil || !called {
		t.Fatalf("WithClaim failed: called=%v err=%v", called, err)
	}
	if ok, err := jm.RenewLease(context.Background(), "j1", 0, now.Add(time.Minute)); err != nil || !ok {
		t.Fatalf("RenewLease failed: %v %v", ok, err)
	}
	if claimed, err := jm.ClaimNextPending("w1", now.Add(time.Minute), now); err != nil || claimed == nil {
		t.Fatalf("ClaimNextPending failed: %+v %v", claimed, err)
	}

	rm := NewKnowledgeRequestRepository(db).WithDB(db)
	_ = rm.Insert(&entity.KnowledgeRequestEntity{OwnerID: "u1", Operation: "text", RequestKey: "k1", RequestHash: "h", DocumentID: "d1", VersionID: "v1", CreatedAt: now})
	if r, err := rm.FindByIdempotency("u1", "text", "k1"); err != nil || r == nil {
		t.Fatal(err)
	}

	pm := NewProjectKnowledgeBaseRepository(db).WithDB(db)
	if ids, err := pm.ListBaseIDsByProject("p1", "u1"); err != nil || len(ids) != 1 {
		t.Fatal(err)
	}
	_ = pm.Upsert(&entity.ProjectKnowledgeBaseEntity{ProjectID: "p1", KnowledgeBaseID: "kb1", OwnerID: "u1", CreatedAt: now})
	_ = pm.Delete("p1", "kb1", "u1")

	// Not-found branches
	found = false
	if r, _ := bm.SelectByID("x"); r != nil {
		t.Fatal("expected nil")
	}
	if r, _ := bm.SelectByIDForUpdate("x"); r != nil {
		t.Fatal("expected nil")
	}
	if r, _ := dm.SelectByID("x"); r != nil {
		t.Fatal("expected nil")
	}
	if r, _ := dm.SelectByIDAndBase("x", "kb1"); r != nil {
		t.Fatal("expected nil")
	}
	if r, _ := vm.SelectByID("x"); r != nil {
		t.Fatal("expected nil")
	}
	if r, _ := sm.SelectByID("x"); r != nil {
		t.Fatal("expected nil")
	}
	if r, _ := cm.SelectByIDAndBase("x", "kb1"); r != nil {
		t.Fatal("expected nil")
	}
	if r, _ := rm.FindByIdempotency("u", "o", "k"); r != nil {
		t.Fatal("expected nil")
	}
	if r, _ := jm.ClaimNextPending("w1", now, now); r != nil {
		t.Fatal("expected nil")
	}
	if err := jm.WithClaim(job, func(*gorm.DB) error { t.Fatal("should not run"); return nil }); err != nil {
		t.Fatal(err)
	}
}
