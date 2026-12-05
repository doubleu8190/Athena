package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"strings"
	"sync"
	"testing"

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

var (
	kbErrOnce sync.Once
	kbErrMu   sync.Mutex
	kbErrHs   = map[string]func(bool, string) (driver.Rows, error){}
)

type kbErrDrv struct{}

func (d *kbErrDrv) Open(dsn string) (driver.Conn, error) {
	kbErrMu.Lock()
	fn := kbErrHs[dsn]
	kbErrMu.Unlock()
	return &kbErrConn{fn: fn}, nil
}

type kbErrConn struct {
	fn func(isExec bool, q string) (driver.Rows, error)
}

func (c *kbErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *kbErrConn) Close() error                        { return nil }
func (c *kbErrConn) Begin() (driver.Tx, error)           { return &kbsTx{}, nil }
func (c *kbErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &kbsTx{}, nil
}
func (c *kbErrConn) ExecContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Result, error) {
	if c.fn != nil {
		if _, err := c.fn(true, q); err != nil {
			return nil, err
		}
	}
	return kbsRes{n: 1}, nil
}
func (c *kbErrConn) QueryContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Rows, error) {
	if c.fn != nil {
		return c.fn(false, q)
	}
	return &kbsRows{}, nil
}

func TestKnowledgeServicesDBErrorsAndNotFound(t *testing.T) {
	kbErrOnce.Do(func() { sql.Register("kb_svc_err_pg", &kbErrDrv{}) })
	dbErr := errors.New("db boom")
	mode := "err"

	kbErrMu.Lock()
	kbErrHs[t.Name()] = func(isExec bool, q string) (driver.Rows, error) {
		if mode == "err" {
			return nil, dbErr
		}
		ql := strings.ToLower(q)
		if strings.Contains(ql, `from "users"`) {
			return &kbsRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"u1", "super_admin", "active"}}}, nil
		}
		return &kbsRows{cols: []string{"id"}}, nil
	}
	kbErrMu.Unlock()
	t.Cleanup(func() { kbErrMu.Lock(); delete(kbErrHs, t.Name()); kbErrMu.Unlock() })

	sqlDB, _ := sql.Open("kb_svc_err_pg", t.Name())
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
	searchSvc := NewKnowledgeSearchService(bm, cm, accSvc, nil, nil, kbpipe.NewChineseTokenizer(), 0.35, config.RerankProperties{CandidateLimit: 10})

	// DB errors
	if _, err := kbSvc.CreateBase("u1", &kbmodel.KnowledgeBaseRequest{Name: "KB"}); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := kbSvc.ListBases("u1", 1, 10, "", ""); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := kbSvc.GetBase("u1", "kb1"); err == nil {
		t.Fatal("expected db err")
	}
	n := "N"
	if _, err := kbSvc.UpdateBase("u1", "kb1", &kbmodel.KnowledgeBasePatchRequest{Name: &n}); err == nil {
		t.Fatal("expected db err")
	}
	if err := kbSvc.DeleteBase("u1", "kb1"); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := kbSvc.ListProjectBases("u1", "p1"); err == nil {
		t.Fatal("expected db err")
	}
	if err := kbSvc.BindProjectBase("u1", "p1", "kb1"); err == nil {
		t.Fatal("expected db err")
	}
	if err := kbSvc.UnbindProjectBase("u1", "p1", "kb1"); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := docSvc.ImportText(context.Background(), "u1", "kb1", "k1", &kbmodel.KnowledgeTextRequest{Title: "T", Text: "B"}); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := docSvc.ImportUpload(context.Background(), "u1", "kb1", "k2", "a.txt", "text/plain", []byte("hi")); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := docSvc.ReplaceText(context.Background(), "u1", "kb1", "d1", "k3", &kbmodel.KnowledgeTextRequest{Text: "B"}); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := docSvc.ReplaceUpload(context.Background(), "u1", "kb1", "d1", "k4", "a.txt", "text/plain", []byte("hi")); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := docSvc.ListDocuments("u1", "kb1", 1, 10); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := docSvc.GetDocument("u1", "kb1", "d1"); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := docSvc.ListVersions("u1", "kb1", "d1"); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := docSvc.RetryVersion("u1", "kb1", "d1", "v1"); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := docSvc.RenameDocument("u1", "kb1", "d1", "T"); err == nil {
		t.Fatal("expected db err")
	}
	if _, _, _, err := docSvc.OpenSourceDownload(context.Background(), "u1", "kb1", "d1"); err == nil {
		t.Fatal("expected db err")
	}
	if _, _, _, err := docSvc.OpenVersionSourceDownload(context.Background(), "u1", "kb1", "d1", "v1"); err == nil {
		t.Fatal("expected db err")
	}
	if err := docSvc.DeleteDocument("u1", "kb1", "d1"); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := searchSvc.Search(context.Background(), "u1", "Go", nil, 5); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := searchSvc.GetChunk("u1", "kb1", "c1"); err == nil {
		t.Fatal("expected db err")
	}

	// Not found & validation branches
	mode = "empty"
	if _, err := kbSvc.GetBase("u1", "kb1"); err == nil {
		t.Fatal("expected not found")
	}
	blank := "   "
	if _, err := kbSvc.UpdateBase("u1", "kb1", nil); err == nil {
		t.Fatal("expected invalid")
	}
	if _, err := kbSvc.UpdateBase("u1", "kb1", &kbmodel.KnowledgeBasePatchRequest{Name: &blank}); err == nil {
		t.Fatal("expected invalid")
	}
	if err := kbSvc.DeleteBase("u1", "kb1"); err == nil {
		t.Fatal("expected not found")
	}
	if _, err := kbSvc.ListProjectBases("u1", "p1"); err == nil {
		t.Fatal("expected project not found")
	}
	if err := kbSvc.BindProjectBase("u1", "p1", "kb1"); err == nil {
		t.Fatal("expected project not found")
	}
	if _, err := docSvc.ReplaceText(context.Background(), "u1", "kb1", "d1", "", nil); err == nil {
		t.Fatal("expected invalid")
	}
	if _, err := docSvc.ReplaceUpload(context.Background(), "u1", "kb1", "d1", "", "a.txt", "text/plain", nil); err == nil {
		t.Fatal("expected invalid")
	}
	if _, err := docSvc.ListDocuments("u1", "kb1", 1, 10); err == nil {
		t.Fatal("expected kb not found")
	}
	if _, err := docSvc.GetDocument("u1", "kb1", "d1"); err == nil {
		t.Fatal("expected kb not found")
	}
	if _, err := searchSvc.GetChunk("u1", "kb1", "c1"); err == nil {
		t.Fatal("expected kb not found")
	}
}
