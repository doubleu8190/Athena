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

	"athena-golang/src/llm/entity"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type lmRes struct{ n int64 }

func (r lmRes) LastInsertId() (int64, error) { return 0, nil }
func (r lmRes) RowsAffected() (int64, error) { return r.n, nil }

type lmRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *lmRows) Columns() []string { return r.cols }
func (r *lmRows) Close() error      { return nil }
func (r *lmRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type lmHandler struct {
	queryFn func(q string, args []driver.NamedValue) (driver.Rows, error)
}

var (
	lmOnce sync.Once
	lmMu   sync.Mutex
	lmHs   = map[string]*lmHandler{}
)

type lmDrv struct{}

func (d *lmDrv) Open(dsn string) (driver.Conn, error) {
	lmMu.Lock()
	h := lmHs[dsn]
	lmMu.Unlock()
	return &lmConn{h: h}, nil
}

type lmConn struct{ h *lmHandler }

func (c *lmConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *lmConn) Close() error                        { return nil }
func (c *lmConn) Begin() (driver.Tx, error)           { return &lmTx{}, nil }
func (c *lmConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &lmTx{}, nil
}
func (c *lmConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return lmRes{n: 1}, nil
}
func (c *lmConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &lmRows{}, nil
}

type lmTx struct{}

func (t *lmTx) Commit() error   { return nil }
func (t *lmTx) Rollback() error { return nil }

func openLlmRepositoryDB(t *testing.T, h *lmHandler) *gorm.DB {
	t.Helper()
	lmOnce.Do(func() { sql.Register("llm_repository_mock_pg", &lmDrv{}) })
	lmMu.Lock()
	lmHs[t.Name()] = h
	lmMu.Unlock()
	t.Cleanup(func() { lmMu.Lock(); delete(lmHs, t.Name()); lmMu.Unlock() })
	sqlDB, _ := sql.Open("llm_repository_mock_pg", t.Name())
	t.Cleanup(func() { _ = sqlDB.Close() })
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	return db
}

func TestLlmRepositories(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	found := true
	db := openLlmRepositoryDB(t, &lmHandler{
		queryFn: func(q string, args []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			if strings.Contains(ql, "count(*)") {
				return &lmRows{cols: []string{"count"}, data: [][]driver.Value{{int64(3)}}}, nil
			}
			if !found {
				return &lmRows{cols: []string{"id"}}, nil
			}
			switch {
			case strings.Contains(ql, "select d.profile_id"):
				return &lmRows{cols: []string{"profile_id"}, data: [][]driver.Value{{"p1"}}}, nil
			case strings.Contains(ql, `from "llm_default_model_profile"`):
				return &lmRows{cols: []string{"singleton_id", "profile_id"}, data: [][]driver.Value{{int64(1), "p1"}}}, nil
			case strings.Contains(ql, `from "llm_current_compression_policy"`):
				return &lmRows{cols: []string{"singleton_id", "policy_version_id"}, data: [][]driver.Value{{int64(1), "cp1"}}}, nil
			case strings.Contains(ql, "llm_compression_policy_versions"):
				return &lmRows{
					cols: []string{"id", "compression_model_profile_id", "trigger_tokens", "recent_ratio", "recent_token_cap", "summary_ratio", "summary_token_cap", "created_at"},
					data: [][]driver.Value{{"cp1", "p1", int64(48000), 0.25, int64(20000), 0.08, int64(4000), now}},
				}, nil
			default:
				return &lmRows{
					cols: []string{"id", "name", "protocol", "base_url", "model", "enabled", "visible_to_users", "version", "created_at", "updated_at"},
					data: [][]driver.Value{{"p1", "GPT", "openai", "https://api.local", "gpt-4o", true, true, int64(1), now, now}},
				}, nil
			}
		},
	})

	pm := NewLlmModelProfileVersionRepository(db).WithDB(db)
	_ = pm.Insert(&entity.LlmModelProfileVersionEntity{ID: "p1", CreatedAt: now, UpdatedAt: now})
	_ = pm.UpdateByID(&entity.LlmModelProfileVersionEntity{ID: "p1", CreatedAt: now, UpdatedAt: now})
	if r, err := pm.SelectByID("p1"); err != nil || r == nil {
		t.Fatalf("SelectByID: %v", err)
	}
	if r, err := pm.SelectActiveByIDForUpdate("p1"); err != nil || r == nil {
		t.Fatalf("SelectActiveByIDForUpdate: %v", err)
	}
	if r, err := pm.SelectEnabledByIDForShare("p1"); err != nil || r == nil {
		t.Fatalf("SelectEnabledByIDForShare: %v", err)
	}
	if rows, err := pm.ListNotDeleted(); err != nil || len(rows) != 1 {
		t.Fatalf("ListNotDeleted: %v", err)
	}
	if rows, err := pm.ListUserVisibleEnabled(); err != nil || len(rows) != 1 {
		t.Fatalf("ListUserVisibleEnabled: %v", err)
	}
	if cnt, err := pm.CountActiveSubagentsByModelProfileID("p1"); err != nil || cnt != 3 {
		t.Fatalf("CountActiveSubagentsByModelProfileID: %d %v", cnt, err)
	}

	dm := NewLlmDefaultModelProfileRepository(db).WithDB(db)
	if r, err := dm.SelectForUpdate(); err != nil || r == nil || r.ProfileID != "p1" {
		t.Fatalf("SelectForUpdate: %+v %v", r, err)
	}
	if id, err := dm.SelectActiveDefaultProfileID(); err != nil || id != "p1" {
		t.Fatalf("SelectActiveDefaultProfileID: %q %v", id, err)
	}
	if err := dm.UpsertDefault("p1"); err != nil {
		t.Fatalf("UpsertDefault: %v", err)
	}

	cm := NewLlmCompressionPolicyVersionRepository(db).WithDB(db)
	_ = cm.Insert(&entity.LlmCompressionPolicyVersionEntity{ID: "cp1", CompressionModelProfileID: "p1", CreatedAt: now})
	if r, err := cm.SelectByID("cp1"); err != nil || r == nil {
		t.Fatalf("SelectByID: %v", err)
	}

	ccm := NewLlmCurrentCompressionPolicyRepository(db).WithDB(db)
	if r, err := ccm.SelectForUpdate(); err != nil || r == nil {
		t.Fatalf("SelectForUpdate: %v", err)
	}
	if r, err := ccm.SelectCurrentPolicyVersion(); err != nil || r == nil || r.ID != "cp1" {
		t.Fatalf("SelectCurrentPolicyVersion: %+v %v", r, err)
	}
	if err := ccm.UpsertCurrent("cp1"); err != nil {
		t.Fatalf("UpsertCurrent: %v", err)
	}

	// Not found branches
	found = false
	if r, err := pm.SelectByID("x"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := pm.SelectActiveByIDForUpdate("x"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := pm.SelectEnabledByIDForShare("x"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := dm.SelectForUpdate(); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := cm.SelectByID("x"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := ccm.SelectForUpdate(); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
	if r, err := ccm.SelectCurrentPolicyVersion(); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
}
