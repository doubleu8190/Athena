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

	projrepository "athena-golang/src/project/repository"
	projmodel "athena-golang/src/project/model"
	sessrepository "athena-golang/src/session/repository"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type psRes struct{ n int64 }

func (r psRes) LastInsertId() (int64, error) { return 0, nil }
func (r psRes) RowsAffected() (int64, error) { return r.n, nil }

type psRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *psRows) Columns() []string { return r.cols }
func (r *psRows) Close() error      { return nil }
func (r *psRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type psH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	psOnce sync.Once
	psMu   sync.Mutex
	psHs   = map[string]*psH{}
)

type psDrv struct{}

func (d *psDrv) Open(dsn string) (driver.Conn, error) {
	psMu.Lock()
	h := psHs[dsn]
	psMu.Unlock()
	return &psConn{h: h}, nil
}

type psConn struct{ h *psH }

func (c *psConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *psConn) Close() error                        { return nil }
func (c *psConn) Begin() (driver.Tx, error)           { return &psTx{}, nil }
func (c *psConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &psTx{}, nil
}
func (c *psConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return psRes{n: 1}, nil
}
func (c *psConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &psRows{}, nil
}

type psTx struct{}

func (t *psTx) Commit() error   { return nil }
func (t *psTx) Rollback() error { return nil }

func TestProjectService(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	projFound := true
	hasSessions := int64(0)
	activeRuns := int64(0)
	boundSess := []driver.Value{"s1"}

	psOnce.Do(func() { sql.Register("proj_svc_mock_pg", &psDrv{}) })
	psMu.Lock()
	psHs[t.Name()] = &psH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "from runs"):
				return &psRows{cols: []string{"count"}, data: [][]driver.Value{{activeRuns}}}, nil
			case strings.Contains(ql, "select id from sessions"):
				return &psRows{cols: []string{"id"}, data: [][]driver.Value{boundSess}}, nil
			case strings.Contains(ql, "count(*)") && strings.Contains(ql, "sessions"):
				return &psRows{cols: []string{"count"}, data: [][]driver.Value{{hasSessions}}}, nil
			case strings.Contains(ql, "count(*)"):
				return &psRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			default:
				if !projFound {
					return &psRows{cols: []string{"id"}}, nil
				}
				return &psRows{
					cols: []string{"id", "owner_id", "name", "created_at", "updated_at"},
					data: [][]driver.Value{{"p1", "u1", "Proj", now, now}},
				}, nil
			}
		},
	}
	psMu.Unlock()
	t.Cleanup(func() { psMu.Lock(); delete(psHs, t.Name()); psMu.Unlock() })

	sqlDB, _ := sql.Open("proj_svc_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := NewProjectService(db, projrepository.NewProjectRepository(db), sessrepository.NewSessionRepository(db))

	// Create validation & success
	if _, err := svc.Create("", nil); err == nil {
		t.Fatalf("expected invalid")
	}
	name, desc, inst := "My Proj", "Desc", "Line1\nLine2\t!"
	badCtrl := "bad\x00"
	if _, err := svc.Create("u1", &projmodel.ProjectCreateRequest{Name: &badCtrl}); err == nil {
		t.Fatalf("expected name invalid")
	}
	if _, err := svc.Create("u1", &projmodel.ProjectCreateRequest{Name: &name, Description: &badCtrl}); err == nil {
		t.Fatalf("expected desc invalid")
	}
	if _, err := svc.Create("u1", &projmodel.ProjectCreateRequest{Name: &name, Instructions: &badCtrl}); err == nil {
		t.Fatalf("expected inst invalid")
	}
	if _, err := svc.Create("u1", &projmodel.ProjectCreateRequest{Name: &name, DefaultSkillIDs: []string{""}}); err == nil {
		t.Fatalf("expected skills invalid")
	}
	created, err := svc.Create("u1", &projmodel.ProjectCreateRequest{
		Name:            &name,
		Description:     &desc,
		Instructions:    &inst,
		DefaultSkillIDs: []string{"sk1", "sk1", "sk2"},
	})
	if err != nil || len(created.DefaultSkillIDs) != 2 {
		t.Fatalf("Create failed: %+v %v", created, err)
	}

	// Get & List
	if got, err := svc.Get("u1", "p1"); err != nil || got.ID != "p1" {
		t.Fatalf("Get failed: %+v %v", got, err)
	}
	if _, err := svc.List("u1", 0, 10); err == nil {
		t.Fatalf("expected invalid pagination")
	}
	if list, err := svc.List("u1", 1, 10); err != nil || len(list.Items) != 1 {
		t.Fatalf("List failed: %+v %v", list, err)
	}

	// Update
	if _, err := svc.Update("u1", "p1", nil); err == nil {
		t.Fatalf("expected invalid update")
	}
	upd, err := svc.Update("u1", "p1", &projmodel.ProjectUpdateRequest{
		HasName: true, Name: &name, HasDescription: true, Description: &desc,
		HasInstructions: true, Instructions: &inst, HasDefaultSkillIDs: true, DefaultSkillIDs: []string{"sk1"},
	})
	if err != nil || upd.Name != name {
		t.Fatalf("Update failed: %+v %v", upd, err)
	}

	// Delete: has sessions without detach -> 409, detach with active runs -> 409, detach success, normal delete success
	hasSessions = 1
	if err := svc.Delete("u1", "p1", false); err == nil {
		t.Fatalf("expected project_has_sessions")
	}
	activeRuns = 1
	if err := svc.Delete("u1", "p1", true); err == nil {
		t.Fatalf("expected session_has_active_run")
	}
	activeRuns = 0
	if err := svc.Delete("u1", "p1", true); err != nil {
		t.Fatalf("Delete with detach failed: %v", err)
	}
	hasSessions = 0
	if err := svc.Delete("u1", "p1", false); err != nil {
		t.Fatalf("Delete without detach failed: %v", err)
	}

	// Not found
	projFound = false
	if _, err := svc.Get("u1", "p1"); err == nil {
		t.Fatalf("expected not found")
	}
	if err := svc.Delete("u1", "p1", false); err == nil {
		t.Fatalf("expected not found on delete")
	}
}
