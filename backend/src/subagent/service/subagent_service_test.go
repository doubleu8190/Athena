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

	accrepository "athena-golang/src/access/repository"
	accservice "athena-golang/src/access/service"
	llmrepository "athena-golang/src/llm/repository"
	mcprepository "athena-golang/src/mcp/repository"
	orgrepository "athena-golang/src/org/repository"
	secmodel "athena-golang/src/security/model"
	subrepository "athena-golang/src/subagent/repository"
	submodel "athena-golang/src/subagent/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type sasRes struct{ n int64 }

func (r sasRes) LastInsertId() (int64, error) { return 0, nil }
func (r sasRes) RowsAffected() (int64, error) { return r.n, nil }

type sasRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *sasRows) Columns() []string { return r.cols }
func (r *sasRows) Close() error      { return nil }
func (r *sasRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type sasH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	sasOnce sync.Once
	sasMu   sync.Mutex
	sasHs   = map[string]*sasH{}
)

type sasDrv struct{}

func (d *sasDrv) Open(dsn string) (driver.Conn, error) {
	sasMu.Lock()
	h := sasHs[dsn]
	sasMu.Unlock()
	return &sasConn{h: h}, nil
}

type sasConn struct{ h *sasH }

func (c *sasConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *sasConn) Close() error                        { return nil }
func (c *sasConn) Begin() (driver.Tx, error)           { return &sasTx{}, nil }
func (c *sasConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &sasTx{}, nil
}
func (c *sasConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return sasRes{n: 1}, nil
}
func (c *sasConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &sasRows{}, nil
}

type sasTx struct{}

func (t *sasTx) Commit() error   { return nil }
func (t *sasTx) Rollback() error { return nil }

func TestSubagentService(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	slugCount := int64(0)
	saFound := true

	sasOnce.Do(func() { sql.Register("subagent_svc_mock_pg", &sasDrv{}) })
	sasMu.Lock()
	sasHs[t.Name()] = &sasH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "count(*)"):
				return &sasRows{cols: []string{"count"}, data: [][]driver.Value{{slugCount}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &sasRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"admin1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "llm_model_profile_versions"`):
				return &sasRows{cols: []string{"id", "name", "enabled"}, data: [][]driver.Value{{"p1", "GPT", true}}}, nil
			case strings.Contains(ql, `from "mcp_servers"`):
				return &sasRows{cols: []string{"id", "name", "visibility_scope", "enabled"}, data: [][]driver.Value{{"srv1", "Srv1", "company", true}}}, nil
			case strings.Contains(ql, `from "mcp_tools"`):
				return &sasRows{cols: []string{"id", "server_id", "model_name", "description", "requires_approval"}, data: [][]driver.Value{{"mcpt1", "srv1", "mcp_echo", "echo", false}}}, nil
			case strings.Contains(ql, `from "subagents"`):
				if !saFound {
					return &sasRows{cols: []string{"id"}}, nil
				}
				return &sasRows{
					cols: []string{"id", "slug", "name", "description", "system_prompt", "enabled", "visibility_scope", "version", "created_at", "updated_at"},
					data: [][]driver.Value{{"sa1", "research", "Research", "Desc", "Prompt", true, "company", int64(1), now, now}},
				}, nil
			default:
				return &sasRows{}, nil
			}
		},
	}
	sasMu.Unlock()
	t.Cleanup(func() { sasMu.Lock(); delete(sasHs, t.Name()); sasMu.Unlock() })

	sqlDB, _ := sql.Open("subagent_svc_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	accSvc := accservice.NewAccessPolicyService(
		db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db),
		accrepository.NewResourceVisibilityGrantRepository(db),
	)
	svc := NewSubagentService(
		db, subrepository.NewSubagentRepository(db), mcprepository.NewMcpServerRepository(db),
		mcprepository.NewMcpToolRepository(db), llmrepository.NewLlmModelProfileVersionRepository(db), accSvc,
	)

	actor := &secmodel.AuthContext{User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	if _, err := svc.ListSubagents(nil, 0, 10, nil); err == nil {
		t.Fatalf("expected forbidden")
	}
	en := true
	if list, err := svc.ListSubagents(actor, 0, 10, &en); err != nil || list.Total != 1 {
		t.Fatalf("ListSubagents failed: %+v %v", list, err)
	}
	if avail, err := svc.ListAvailableTools(actor); err != nil || len(avail.Groups) != 2 {
		t.Fatalf("ListAvailableTools failed: %+v %v", avail, err)
	}

	// Create validation errors & success
	if _, err := svc.CreateSubagent(actor, nil); err == nil {
		t.Fatalf("expected invalid on nil")
	}
	if _, err := svc.CreateSubagent(actor, &submodel.SubagentCreateRequest{Slug: "admin"}); err == nil {
		t.Fatalf("expected reserved slug error")
	}
	mp := "p1"
	maxLlm, timeout := 5, 60
	created, err := svc.CreateSubagent(actor, &submodel.SubagentCreateRequest{
		Slug:           "research",
		Name:           "Research",
		Description:    "Desc",
		SystemPrompt:   "Prompt",
		ModelProfileID: &mp,
		AllowedToolIDs: []string{"builtin_knowledge_search", "mcpt1"},
		Enabled:        &en,
		MaxLlmRequests: &maxLlm,
		TimeoutSeconds: &timeout,
	})
	if err != nil || created.Slug != "research" {
		t.Fatalf("CreateSubagent failed: %+v %v", created, err)
	}
	// Forbidden tool & slug conflict
	if _, err := svc.CreateSubagent(actor, &submodel.SubagentCreateRequest{
		Slug: "res2", Name: "N", Description: "D", SystemPrompt: "P",
		AllowedToolIDs: []string{"dispatch_subagents"},
	}); err == nil {
		t.Fatalf("expected forbidden tool error")
	}
	slugCount = 1
	if _, err := svc.CreateSubagent(actor, &submodel.SubagentCreateRequest{
		Slug: "research", Name: "N", Description: "D", SystemPrompt: "P",
	}); err == nil {
		t.Fatalf("expected slug conflict")
	}
	slugCount = 0

	// GetSubagent, UpdateSubagent, SetSubagentEnabled, DeleteSubagent, ListEnabledSubagentsForUser
	if got, err := svc.GetSubagent(actor, "sa1"); err != nil || got.ID != "sa1" {
		t.Fatalf("GetSubagent failed: %+v %v", got, err)
	}
	badVer := 99
	if _, err := svc.UpdateSubagent(actor, "sa1", &submodel.SubagentUpdateRequest{Version: &badVer}); err == nil {
		t.Fatalf("expected version conflict")
	}
	okVer := 1
	newName, newDesc, newPrompt, visComp := "Res2", "D2", "P2", "company"
	if upd, err := svc.UpdateSubagent(actor, "sa1", &submodel.SubagentUpdateRequest{
		Version: &okVer, Name: &newName, Description: &newDesc, SystemPrompt: &newPrompt,
		ModelProfileID: &mp, AllowedToolIDs: []string{"builtin_knowledge_search"},
		MaxLlmRequests: &maxLlm, TimeoutSeconds: &timeout, VisibilityScope: &visComp,
	}); err != nil || upd.Version != 2 {
		t.Fatalf("UpdateSubagent failed: %+v %v", upd, err)
	}
	fa := false
	if res, err := svc.SetSubagentEnabled(actor, "sa1", &fa); err != nil || res.Enabled {
		t.Fatalf("SetSubagentEnabled failed: %+v %v", res, err)
	}
	if err := svc.DeleteSubagent(actor, "sa1"); err != nil {
		t.Fatalf("DeleteSubagent failed: %v", err)
	}
	if list, err := svc.ListEnabledSubagentsForUser("admin1"); err != nil || len(list) != 1 {
		t.Fatalf("ListEnabledSubagentsForUser failed: %+v %v", list, err)
	}

	// Validators edge cases
	badLlm := 999
	badTimeout := 1
	if err := validateMaxLlm(&badLlm); err == nil {
		t.Fatalf("expected max llm invalid")
	}
	if err := validateTimeout(&badTimeout); err == nil {
		t.Fatalf("expected timeout invalid")
	}
	if _, _, err := toSubagentGrantInputs([]submodel.VisibilityGrantDTO{{TargetType: "bad"}}); err == nil {
		t.Fatalf("expected grant invalid")
	}

	saFound = false
	if _, err := svc.GetSubagent(actor, "sa1"); err == nil {
		t.Fatalf("expected not found")
	}
}
