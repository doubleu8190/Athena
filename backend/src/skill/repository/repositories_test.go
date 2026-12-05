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

	"athena-golang/src/skill/entity"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type skmRes struct{ n int64 }

func (r skmRes) LastInsertId() (int64, error) { return 0, nil }
func (r skmRes) RowsAffected() (int64, error) { return r.n, nil }

type skmRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *skmRows) Columns() []string { return r.cols }
func (r *skmRows) Close() error      { return nil }
func (r *skmRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type skmH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	skmOnce sync.Once
	skmMu   sync.Mutex
	skmHs   = map[string]*skmH{}
)

type skmDrv struct{}

func (d *skmDrv) Open(dsn string) (driver.Conn, error) {
	skmMu.Lock()
	h := skmHs[dsn]
	skmMu.Unlock()
	return &skmConn{h: h}, nil
}

type skmConn struct{ h *skmH }

func (c *skmConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *skmConn) Close() error                        { return nil }
func (c *skmConn) Begin() (driver.Tx, error)           { return &skmTx{}, nil }
func (c *skmConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &skmTx{}, nil
}
func (c *skmConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return skmRes{n: 1}, nil
}
func (c *skmConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &skmRows{}, nil
}

type skmTx struct{}

func (t *skmTx) Commit() error   { return nil }
func (t *skmTx) Rollback() error { return nil }

func openSkillRepositoryDB(t *testing.T, fn func(string, []driver.NamedValue) (driver.Rows, error)) *gorm.DB {
	t.Helper()
	skmOnce.Do(func() { sql.Register("skill_repository_mock_pg", &skmDrv{}) })
	skmMu.Lock()
	skmHs[t.Name()] = &skmH{queryFn: fn}
	skmMu.Unlock()
	t.Cleanup(func() { skmMu.Lock(); delete(skmHs, t.Name()); skmMu.Unlock() })
	sqlDB, err := sql.Open("skill_repository_mock_pg", t.Name())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = sqlDB.Close() })
	db, err := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	return db
}

func TestSkillRepositories(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	found := true
	db := openSkillRepositoryDB(t, func(q string, _ []driver.NamedValue) (driver.Rows, error) {
		ql := strings.ToLower(q)
		switch {
		case strings.Contains(ql, "coalesce(max(ordinal)"):
			return &skmRows{cols: []string{"coalesce"}, data: [][]driver.Value{{int64(3)}}}, nil
		case strings.Contains(ql, "count(*)"):
			return &skmRows{cols: []string{"count"}, data: [][]driver.Value{{int64(2)}}}, nil
		case strings.Contains(ql, `from "skills"`):
			if !found {
				return &skmRows{cols: []string{"id"}}, nil
			}
			return &skmRows{cols: []string{"id", "slug", "scope", "created_at", "updated_at"}, data: [][]driver.Value{{"sk1", "demo", "company", now, now}}}, nil
		case strings.Contains(ql, `from "skill_versions"`):
			if !found {
				return &skmRows{cols: []string{"id"}}, nil
			}
			return &skmRows{cols: []string{"id", "skill_id", "ordinal", "guide", "created_at"}, data: [][]driver.Value{{"v1", "sk1", int64(1), "g", now}}}, nil
		case strings.Contains(ql, `from "skill_executions"`):
			if !found {
				return &skmRows{cols: []string{"id"}}, nil
			}
			return &skmRows{cols: []string{"id", "tool_call_record_id", "skill_id", "status", "created_at"}, data: [][]driver.Value{{"e1", "tc1", "sk1", "succeeded", now}}}, nil
		default:
			return &skmRows{}, nil
		}
	})

	sm := NewSkillRepository(db).WithDB(db)
	if err := sm.Insert(&entity.SkillEntity{ID: "sk1", Slug: "demo", Scope: "company", CreatedAt: now, UpdatedAt: now}); err != nil {
		t.Fatal(err)
	}
	if err := sm.UpdateByID(&entity.SkillEntity{ID: "sk1", Slug: "demo", Scope: "company", CreatedAt: now, UpdatedAt: now}); err != nil {
		t.Fatal(err)
	}
	if r, err := sm.SelectByID("sk1"); err != nil || r == nil {
		t.Fatalf("SelectByID failed: %v %v", r, err)
	}
	if r, err := sm.SelectByIDForUpdate("sk1"); err != nil || r == nil {
		t.Fatalf("SelectByIDForUpdate failed: %v %v", r, err)
	}
	if rs, err := sm.ListNotDeleted(); err != nil || len(rs) != 1 {
		t.Fatalf("ListNotDeleted failed")
	}
	if rs, err := sm.ListPersonalByOwner("u1"); err != nil || len(rs) != 1 {
		t.Fatalf("ListPersonalByOwner failed")
	}
	if cnt, err := sm.CountActiveBySlug("demo", "personal", "u1", "sk2"); err != nil || cnt != 2 {
		t.Fatalf("CountActiveBySlug personal failed")
	}
	if cnt, err := sm.CountActiveBySlug("demo", "company", "", ""); err != nil || cnt != 2 {
		t.Fatalf("CountActiveBySlug company failed")
	}

	vm := NewSkillVersionRepository(db).WithDB(db)
	if err := vm.Insert(&entity.SkillVersionEntity{ID: "v1", SkillID: "sk1", Ordinal: 1, Guide: "g", CreatedAt: now}); err != nil {
		t.Fatal(err)
	}
	if r, err := vm.SelectByID("v1"); err != nil || r == nil {
		t.Fatal(err)
	}
	if r, err := vm.SelectByIDAndSkill("v1", "sk1"); err != nil || r == nil {
		t.Fatal(err)
	}
	if rs, err := vm.ListByIDs(nil); err != nil || rs != nil {
		t.Fatal("expected nil for empty ids")
	}
	if rs, err := vm.ListByIDs([]string{"v1"}); err != nil || len(rs) != 1 {
		t.Fatal(err)
	}
	if rs, err := vm.ListBySkill("sk1"); err != nil || len(rs) != 1 {
		t.Fatal(err)
	}
	if rs, total, err := vm.ListBySkillPaged("sk1", 1, 10); err != nil || len(rs) != 1 || total != 2 {
		t.Fatal(err)
	}
	if maxOrd, err := vm.SelectMaxOrdinal("sk1"); err != nil || maxOrd != 3 {
		t.Fatalf("SelectMaxOrdinal = %d %v", maxOrd, err)
	}
	if r, err := vm.FindByIdempotency("import", "k1", "u1"); err != nil || r == nil {
		t.Fatal(err)
	}

	em := NewSkillExecutionRepository(db).WithDB(db)
	if err := em.Insert(&entity.SkillExecutionEntity{ID: "e1", ToolCallRecordID: "tc1", SkillID: "sk1", Status: "running", CreatedAt: now}); err != nil {
		t.Fatal(err)
	}
	if err := em.UpdateByID(&entity.SkillExecutionEntity{ID: "e1", ToolCallRecordID: "tc1", SkillID: "sk1", Status: "succeeded", CreatedAt: now}); err != nil {
		t.Fatal(err)
	}
	if r, err := em.SelectByToolCallRecordID("tc1"); err != nil || r == nil {
		t.Fatal(err)
	}

	// Not-found branches
	found = false
	if r, err := sm.SelectByID("x"); err != nil || r != nil {
		t.Fatal("expected nil")
	}
	if r, err := sm.SelectByIDForUpdate("x"); err != nil || r != nil {
		t.Fatal("expected nil")
	}
	if r, err := vm.SelectByID("x"); err != nil || r != nil {
		t.Fatal("expected nil")
	}
	if r, err := vm.SelectByIDAndSkill("x", "sk1"); err != nil || r != nil {
		t.Fatal("expected nil")
	}
	if r, err := vm.FindByIdempotency("op", "k", "u"); err != nil || r != nil {
		t.Fatal("expected nil")
	}
	if r, err := em.SelectByToolCallRecordID("x"); err != nil || r != nil {
		t.Fatal("expected nil")
	}
}
