package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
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

var (
	saErrOnce sync.Once
	saErrMu   sync.Mutex
	saErrHs   = map[string]func(bool, string) (driver.Rows, error){}
)

type saErrDrv struct{}

func (d *saErrDrv) Open(dsn string) (driver.Conn, error) {
	saErrMu.Lock()
	fn := saErrHs[dsn]
	saErrMu.Unlock()
	return &saErrConn{fn: fn}, nil
}

type saErrConn struct {
	fn func(isExec bool, q string) (driver.Rows, error)
}

func (c *saErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *saErrConn) Close() error                        { return nil }
func (c *saErrConn) Begin() (driver.Tx, error)           { return &sasTx{}, nil }
func (c *saErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &sasTx{}, nil
}
func (c *saErrConn) ExecContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Result, error) {
	if c.fn != nil {
		if _, err := c.fn(true, q); err != nil {
			return nil, err
		}
	}
	return sasRes{n: 1}, nil
}
func (c *saErrConn) QueryContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Rows, error) {
	if c.fn != nil {
		return c.fn(false, q)
	}
	return &sasRows{}, nil
}

func TestSubagentServiceDBErrorsAndEdges(t *testing.T) {
	saErrOnce.Do(func() { sql.Register("subagent_svc_err_pg", &saErrDrv{}) })
	dbErr := errors.New("db boom")
	now := time.Now().UTC().Truncate(time.Second)
	mode := "err"

	saErrMu.Lock()
	saErrHs[t.Name()] = func(isExec bool, q string) (driver.Rows, error) {
		if mode == "err" {
			return nil, dbErr
		}
		ql := strings.ToLower(q)
		if mode == "empty" {
			if strings.Contains(ql, `from "users"`) {
				return &sasRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"admin1", "super_admin", "active"}}}, nil
			}
			if strings.Contains(ql, "count(*)") {
				return &sasRows{cols: []string{"count"}, data: [][]driver.Value{{int64(0)}}}, nil
			}
			return &sasRows{cols: []string{"id"}}, nil
		}
		if mode == "dept_ok" {
			switch {
			case strings.Contains(ql, "count(*)"):
				return &sasRows{cols: []string{"count"}, data: [][]driver.Value{{int64(0)}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &sasRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"admin1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "departments"`):
				return &sasRows{cols: []string{"id", "name", "status"}, data: [][]driver.Value{{"d1", "Eng", "active"}}}, nil
			case strings.Contains(ql, `from "subagents"`):
				return &sasRows{
					cols: []string{"id", "slug", "name", "description", "system_prompt", "enabled", "visibility_scope", "owner_department_id", "version", "created_at", "updated_at"},
					data: [][]driver.Value{{"sa1", "res", "Res", "D", "P", true, "department", "d1", int64(1), now, now}},
				}, nil
			default:
				return &sasRows{cols: []string{"id"}}, nil
			}
		}
		return &sasRows{cols: []string{"id"}}, nil
	}
	saErrMu.Unlock()
	t.Cleanup(func() { saErrMu.Lock(); delete(saErrHs, t.Name()); saErrMu.Unlock() })

	sqlDB, _ := sql.Open("subagent_svc_err_pg", t.Name())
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
	en := true

	// DB error propagation
	if _, err := svc.ListSubagents(actor, 0, 10, nil); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := svc.ListAvailableTools(actor); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := svc.CreateSubagent(actor, &submodel.SubagentCreateRequest{Slug: "s1", Name: "N", Description: "D", SystemPrompt: "P"}); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := svc.GetSubagent(actor, "sa1"); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := svc.UpdateSubagent(actor, "sa1", &submodel.SubagentUpdateRequest{}); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := svc.SetSubagentEnabled(actor, "sa1", &en); err == nil {
		t.Fatal("expected db err")
	}
	if err := svc.DeleteSubagent(actor, "sa1"); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := svc.ListEnabledSubagentsForUser("admin1"); err == nil {
		t.Fatal("expected db err")
	}

	// Validation & not-found branches
	mode = "empty"
	if _, err := svc.CreateSubagent(actor, &submodel.SubagentCreateRequest{Slug: "s1", Name: "", Description: "D", SystemPrompt: "P"}); err == nil {
		t.Fatal("expected invalid name")
	}
	if _, err := svc.CreateSubagent(actor, &submodel.SubagentCreateRequest{Slug: "s1", Name: "N", Description: "", SystemPrompt: "P"}); err == nil {
		t.Fatal("expected invalid desc")
	}
	if _, err := svc.CreateSubagent(actor, &submodel.SubagentCreateRequest{Slug: "s1", Name: "N", Description: "D", SystemPrompt: ""}); err == nil {
		t.Fatal("expected invalid prompt")
	}
	if _, err := svc.CreateSubagent(actor, &submodel.SubagentCreateRequest{Slug: "s1", Name: "N", Description: "D", SystemPrompt: "P", VisibilityScope: "bad"}); err == nil {
		t.Fatal("expected invalid scope")
	}
	missingMP := "mp_missing"
	if _, err := svc.CreateSubagent(actor, &submodel.SubagentCreateRequest{Slug: "s1", Name: "N", Description: "D", SystemPrompt: "P", ModelProfileID: &missingMP}); err == nil {
		t.Fatal("expected model profile not found")
	}
	if _, err := svc.CreateSubagent(actor, &submodel.SubagentCreateRequest{Slug: "s1", Name: "N", Description: "D", SystemPrompt: "P", AllowedToolIDs: []string{"unknown_tool_id"}}); err == nil {
		t.Fatal("expected unknown tool error")
	}
	if _, err := svc.UpdateSubagent(actor, "sa1", nil); err == nil {
		t.Fatal("expected invalid update req")
	}
	if _, err := svc.UpdateSubagent(actor, "sa1", &submodel.SubagentUpdateRequest{}); err == nil {
		t.Fatal("expected not found on update")
	}
	if _, err := svc.SetSubagentEnabled(actor, "sa1", nil); err == nil {
		t.Fatal("expected invalid enabled")
	}
	if _, err := svc.SetSubagentEnabled(actor, "sa1", &en); err == nil {
		t.Fatal("expected not found on SetSubagentEnabled")
	}
	_ = svc.DeleteSubagent(actor, "sa1")

	// Department visibility + grants on CreateSubagent and UpdateSubagent
	mode = "dept_ok"
	deptID := "d1"
	deptScope := "department"
	v1 := 1
	if _, err := svc.CreateSubagent(actor, &submodel.SubagentCreateRequest{
		Slug: "dept-sa", Name: "N", Description: "D", SystemPrompt: "P",
		VisibilityScope: "department", OwnerDepartmentID: &deptID,
		VisibilityGrants: []submodel.VisibilityGrantDTO{{TargetType: "department", TargetID: "d1", IncludeSubdepartments: true}},
	}); err != nil {
		t.Fatalf("CreateSubagent dept failed: %v", err)
	}
	if _, err := svc.UpdateSubagent(actor, "sa1", &submodel.SubagentUpdateRequest{
		Version: &v1, VisibilityScope: &deptScope, OwnerDepartmentID: &deptID,
		VisibilityGrants: []submodel.VisibilityGrantDTO{{TargetType: "department", TargetID: "d1"}},
	}); err != nil {
		t.Fatalf("UpdateSubagent dept failed: %v", err)
	}
}
