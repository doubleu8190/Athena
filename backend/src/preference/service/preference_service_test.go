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

	orgrepository "athena-golang/src/org/repository"
	prefrepository "athena-golang/src/preference/repository"
	prefmodel "athena-golang/src/preference/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type prsRes struct{ n int64 }

func (r prsRes) LastInsertId() (int64, error) { return 0, nil }
func (r prsRes) RowsAffected() (int64, error) { return r.n, nil }

type prsRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *prsRows) Columns() []string { return r.cols }
func (r *prsRows) Close() error      { return nil }
func (r *prsRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type prsH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	prsOnce sync.Once
	prsMu   sync.Mutex
	prsHs   = map[string]*prsH{}
)

type prsDrv struct{}

func (d *prsDrv) Open(dsn string) (driver.Conn, error) {
	prsMu.Lock()
	h := prsHs[dsn]
	prsMu.Unlock()
	return &prsConn{h: h}, nil
}

type prsConn struct{ h *prsH }

func (c *prsConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *prsConn) Close() error                        { return nil }
func (c *prsConn) Begin() (driver.Tx, error)           { return &prsTx{}, nil }
func (c *prsConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &prsTx{}, nil
}
func (c *prsConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return prsRes{n: 1}, nil
}
func (c *prsConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &prsRows{}, nil
}

type prsTx struct{}

func (t *prsTx) Commit() error   { return nil }
func (t *prsTx) Rollback() error { return nil }

func TestPreferenceService(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	profileFound := true
	memEnabled := true
	memCount := int64(1)
	memFound := true

	prsOnce.Do(func() { sql.Register("pref_svc_mock_pg", &prsDrv{}) })
	prsMu.Lock()
	prsHs[t.Name()] = &prsH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "count(*)"):
				return &prsRows{cols: []string{"count"}, data: [][]driver.Value{{memCount}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &prsRows{cols: []string{"id", "status", "role", "created_at", "updated_at"}, data: [][]driver.Value{{"u1", "active", "member", now, now}}}, nil
			case strings.Contains(ql, "user_work_profiles"):
				if !profileFound {
					return &prsRows{cols: []string{"user_id"}}, nil
				}
				return &prsRows{cols: []string{"user_id", "custom_instructions", "memory_enabled", "updated_at"}, data: [][]driver.Value{{"u1", "Be concise", memEnabled, now}}}, nil
			default:
				if !memFound {
					return &prsRows{cols: []string{"id"}}, nil
				}
				return &prsRows{
					cols: []string{"id", "user_id", "content", "source", "created_at", "updated_at"},
					data: [][]driver.Value{{"m1", "u1", "喜欢简洁中文回复", "manual", now, now}},
				}, nil
			}
		},
	}
	prsMu.Unlock()
	t.Cleanup(func() { prsMu.Lock(); delete(prsHs, t.Name()); prsMu.Unlock() })

	sqlDB, _ := sql.Open("pref_svc_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := NewPreferenceService(db, prefrepository.NewUserWorkProfileRepository(db), prefrepository.NewUserMemoryRepository(db), orgrepository.NewUserRepository(db))

	// GetPreferences (existing + default when missing)
	if p, err := svc.GetPreferences("u1"); err != nil || p.CustomInstructions != "Be concise" {
		t.Fatalf("GetPreferences failed: %+v %v", p, err)
	}
	profileFound = false
	if p, err := svc.GetPreferences("u1"); err != nil || !p.MemoryEnabled || p.UpdatedAt != nil {
		t.Fatalf("GetPreferences default failed: %+v %v", p, err)
	}

	// UpdatePreferences (insert when missing, update when existing)
	inst := "New Inst"
	tr := true
	if _, err := svc.UpdatePreferences("u1", &inst, nil); err == nil {
		t.Fatalf("expected memory_enabled_invalid")
	}
	if p, err := svc.UpdatePreferences("u1", &inst, &tr); err != nil || p.CustomInstructions != inst {
		t.Fatalf("UpdatePreferences insert failed: %+v %v", p, err)
	}
	profileFound = true
	if p, err := svc.UpdatePreferences("u1", &inst, &tr); err != nil || p.CustomInstructions != inst {
		t.Fatalf("UpdatePreferences update failed: %+v %v", p, err)
	}

	// ListMemories, CreateMemory, UpdateMemory, DeleteMemory
	if list, err := svc.ListMemories("u1"); err != nil || list.Total != 1 {
		t.Fatalf("ListMemories failed: %+v %v", list, err)
	}
	memText := "Remember this"
	if created, err := svc.CreateMemory("u1", &memText, ""); err != nil || created.Source != prefmodel.UserMemorySourceManual {
		t.Fatalf("CreateMemory failed: %+v %v", created, err)
	}
	// Limit reached
	memCount = prefmodel.MaxUserMemoriesPerUser
	if _, err := svc.CreateMemory("u1", &memText, prefmodel.UserMemorySourceManual); err == nil {
		t.Fatalf("expected user_memory_limit_reached")
	}
	memCount = 1
	// ChatExplicit when disabled
	memEnabled = false
	if _, err := svc.CreateMemory("u1", &memText, prefmodel.UserMemorySourceChatExplicit); err == nil {
		t.Fatalf("expected user_memory_disabled")
	}
	if ctx, err := svc.GetPreferenceContext("u1"); err != nil || ctx.MemoryEnabled || len(ctx.Memories) != 0 {
		t.Fatalf("GetPreferenceContext disabled failed: %+v %v", ctx, err)
	}
	memEnabled = true
	// BuildPreferencePromptContext
	prompt, err := svc.BuildPreferencePromptContext("u1")
	if err != nil || !strings.Contains(prompt, "Be concise") || !strings.Contains(prompt, "喜欢简洁中文回复") {
		t.Fatalf("BuildPreferencePromptContext failed: %q %v", prompt, err)
	}
	if estimateTokens("") != 0 || estimateTokens("中文abc") <= 0 {
		t.Fatalf("estimateTokens unexpected")
	}

	// UpdateMemory & DeleteMemory
	if upd, err := svc.UpdateMemory("u1", "m1", &memText); err != nil || upd.Content != memText {
		t.Fatalf("UpdateMemory failed: %+v %v", upd, err)
	}
	if err := svc.DeleteMemory("u1", "m1"); err != nil {
		t.Fatalf("DeleteMemory failed: %v", err)
	}
	memFound = false
	if _, err := svc.UpdateMemory("u1", "m1", &memText); err == nil {
		t.Fatalf("expected not found")
	}
	if err := svc.DeleteMemory("u1", "m1"); err == nil {
		t.Fatalf("expected not found")
	}
}
