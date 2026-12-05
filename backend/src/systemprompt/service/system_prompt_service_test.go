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

	authrepository "athena-golang/src/auth/repository"
	orgrepository "athena-golang/src/org/repository"
	secmodel "athena-golang/src/security/model"
	sprepository "athena-golang/src/systemprompt/repository"
	spmodel "athena-golang/src/systemprompt/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type spsRes struct{ n int64 }

func (r spsRes) LastInsertId() (int64, error) { return 0, nil }
func (r spsRes) RowsAffected() (int64, error) { return r.n, nil }

type spsRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *spsRows) Columns() []string { return r.cols }
func (r *spsRows) Close() error      { return nil }
func (r *spsRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type spsH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	spsOnce sync.Once
	spsMu   sync.Mutex
	spsHs   = map[string]*spsH{}
)

type spsDrv struct{}

func (d *spsDrv) Open(dsn string) (driver.Conn, error) {
	spsMu.Lock()
	h := spsHs[dsn]
	spsMu.Unlock()
	return &spsConn{h: h}, nil
}

type spsConn struct{ h *spsH }

func (c *spsConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *spsConn) Close() error                        { return nil }
func (c *spsConn) Begin() (driver.Tx, error)           { return &spsTx{}, nil }
func (c *spsConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &spsTx{}, nil
}
func (c *spsConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return spsRes{n: 1}, nil
}
func (c *spsConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &spsRows{}, nil
}

type spsTx struct{}

func (t *spsTx) Commit() error   { return nil }
func (t *spsTx) Rollback() error { return nil }

func TestSystemPromptService(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	settingFound := true
	verFound := true

	spsOnce.Do(func() { sql.Register("sp_svc_mock_pg", &spsDrv{}) })
	spsMu.Lock()
	spsHs[t.Name()] = &spsH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "count(*)"):
				return &spsRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, `from "auth_sessions"`):
				return &spsRows{cols: []string{"id", "user_id", "token_hash", "expires_at", "created_at"}, data: [][]driver.Value{{"ses1", "admin1", "h", now.Add(time.Hour), now}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &spsRows{cols: []string{"id", "status", "role", "created_at", "updated_at"}, data: [][]driver.Value{{"admin1", "active", "super_admin", now, now}}}, nil
			case strings.Contains(ql, "system_prompt_settings"):
				if !settingFound {
					return &spsRows{cols: []string{"kind"}}, nil
				}
				return &spsRows{cols: []string{"kind", "current_version_id"}, data: [][]driver.Value{{"main", "v1"}}}, nil
			default:
				if !verFound {
					return &spsRows{cols: []string{"id"}}, nil
				}
				return &spsRows{cols: []string{"id", "kind", "content", "created_at"}, data: [][]driver.Value{{"v1", "main", "Current prompt", now}}}, nil
			}
		},
	}
	spsMu.Unlock()
	t.Cleanup(func() { spsMu.Lock(); delete(spsHs, t.Name()); spsMu.Unlock() })

	sqlDB, _ := sql.Open("sp_svc_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := NewSystemPromptService(
		db,
		sprepository.NewSystemPromptVersionRepository(db),
		sprepository.NewSystemPromptSettingRepository(db),
		authrepository.NewAuthSessionRepository(db),
		orgrepository.NewUserRepository(db),
	)

	actor := &secmodel.AuthContext{SessionID: "ses1", User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	if _, err := svc.GetCurrent(nil, "main"); err == nil {
		t.Fatalf("expected forbidden")
	}
	if _, err := svc.GetCurrent(actor, "invalid"); err == nil {
		t.Fatalf("expected invalid kind")
	}
	if cur, err := svc.GetCurrent(actor, "main"); err != nil || cur.ID != "v1" {
		t.Fatalf("GetCurrent failed: %+v %v", cur, err)
	}
	if _, err := svc.ListVersions(actor, "main", 0, 10); err == nil {
		t.Fatalf("expected page invalid")
	}
	if list, err := svc.ListVersions(actor, "main", 1, 10); err != nil || len(list.Items) != 1 {
		t.Fatalf("ListVersions failed: %+v %v", list, err)
	}
	if _, err := svc.GetVersion(actor, "main", ""); err == nil {
		t.Fatalf("expected version invalid")
	}
	if v, err := svc.GetVersion(actor, "main", "v1"); err != nil || v.ID != "v1" {
		t.Fatalf("GetVersion failed: %+v %v", v, err)
	}

	// Save: nil content, empty content, conflict, identical content no-op, new content
	if _, err := svc.Save(actor, "main", spmodel.SystemPromptSaveRequest{ExpectedCurrentVersionID: "v1"}); err == nil {
		t.Fatalf("expected nil content error")
	}
	empty := "   "
	if _, err := svc.Save(actor, "main", spmodel.SystemPromptSaveRequest{Content: &empty, ExpectedCurrentVersionID: "v1"}); err == nil {
		t.Fatalf("expected empty content error")
	}
	same := "Current prompt"
	if _, err := svc.Save(actor, "main", spmodel.SystemPromptSaveRequest{Content: &same, ExpectedCurrentVersionID: "v99"}); err == nil {
		t.Fatalf("expected version conflict")
	}
	if res, err := svc.Save(actor, "main", spmodel.SystemPromptSaveRequest{Content: &same, ExpectedCurrentVersionID: "v1"}); err != nil || res.ID != "v1" {
		t.Fatalf("Save identical failed: %+v %v", res, err)
	}
	next := "Updated prompt"
	if res, err := svc.Save(actor, "main", spmodel.SystemPromptSaveRequest{Content: &next, ExpectedCurrentVersionID: "v1"}); err != nil || res.Content != next {
		t.Fatalf("Save new failed: %+v %v", res, err)
	}

	// Restore: conflict & success
	if _, err := svc.Restore(actor, "main", spmodel.SystemPromptRestoreRequest{SourceVersionID: "v1", ExpectedCurrentVersionID: "v99"}); err == nil {
		t.Fatalf("expected conflict on restore")
	}
	if res, err := svc.Restore(actor, "main", spmodel.SystemPromptRestoreRequest{SourceVersionID: "v1", ExpectedCurrentVersionID: "v1"}); err != nil || res.RestoredFromVersionID == nil {
		t.Fatalf("Restore failed: %+v %v", res, err)
	}

	// Missing setting / missing version
	settingFound = false
	if _, err := svc.GetCurrentInternal("compression"); err == nil {
		t.Fatalf("expected unavailable")
	}
	settingFound = true
	verFound = false
	if _, err := svc.GetVersion(actor, "main", "v1"); err == nil {
		t.Fatalf("expected not found")
	}
}
