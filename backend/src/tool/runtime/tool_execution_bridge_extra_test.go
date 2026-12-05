package runtime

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
	"athena-golang/src/config"
	filerepository "athena-golang/src/file/repository"
	fileservice "athena-golang/src/file/service"
	mcprepository "athena-golang/src/mcp/repository"
	orgentity "athena-golang/src/org/entity"
	orgrepository "athena-golang/src/org/repository"
	prefrepository "athena-golang/src/preference/repository"
	prefservice "athena-golang/src/preference/service"
	sessrepository "athena-golang/src/session/repository"
	"athena-golang/src/storage"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type trRes struct{ n int64 }

func (r trRes) LastInsertId() (int64, error) { return 0, nil }
func (r trRes) RowsAffected() (int64, error) { return r.n, nil }

type trRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *trRows) Columns() []string { return r.cols }
func (r *trRows) Close() error      { return nil }
func (r *trRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type trH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	trOnce sync.Once
	trMu   sync.Mutex
	trHs   = map[string]*trH{}
)

type trDrv struct{}

func (d *trDrv) Open(dsn string) (driver.Conn, error) {
	trMu.Lock()
	h := trHs[dsn]
	trMu.Unlock()
	return &trConn{h: h}, nil
}

type trConn struct{ h *trH }

func (c *trConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *trConn) Close() error                        { return nil }
func (c *trConn) Begin() (driver.Tx, error)           { return &trTx{}, nil }
func (c *trConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &trTx{}, nil
}
func (c *trConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return trRes{n: 1}, nil
}
func (c *trConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &trRows{}, nil
}

type trTx struct{}

func (t *trTx) Commit() error   { return nil }
func (t *trTx) Rollback() error { return nil }

func TestToolRuntimeValidationAndIdentity(t *testing.T) {
	// ValidateToolArguments with empty schema, valid args, invalid args, external $ref, bad regex, draft-04 bool exclusiveMinimum
	if err := ValidateToolArguments(nil, nil); err != nil {
		t.Fatalf("empty schema should pass")
	}
	schema := map[string]any{
		"type": "object",
		"properties": map[string]any{
			"name": map[string]any{"type": "string", "pattern": "[invalid-regex", "$ref": "https://external/ref"},
			"age":  map[string]any{"type": "integer", "exclusiveMinimum": true},
			"tags": map[string]any{"type": "array", "items": map[string]any{"type": "string"}},
		},
		"required": []any{"name"},
	}
	if err := ValidateToolArguments(schema, map[string]any{"name": "ok", "age": 10}); err != nil {
		t.Fatalf("valid args failed: %v", err)
	}
	if err := ValidateToolArguments(schema, map[string]any{}); err == nil {
		t.Fatalf("expected validation error for missing required name")
	}
	// Also test sanitizeSchema with []any items (currently causes compile error -> nil return)
	_ = ValidateToolArguments(map[string]any{
		"type":       "object",
		"properties": map[string]any{"tags": map[string]any{"type": "array", "items": []any{map[string]any{"type": "string"}}}},
	}, map[string]any{})
	if translateSchemaValidationError(nil) != "" {
		t.Fatalf("nil error translate should be empty")
	}
	if got := translateSchemaValidationError(errors.New(strings.Repeat("a", 400))); !strings.HasSuffix(got, "...") {
		t.Fatalf("long error should truncate: %q", got)
	}

	// resolveUserIdentityAttribute
	emp, email, name := "E01", "a@b.c", "Alice"
	u := &orgentity.UserEntity{ID: "u1", EmployeeNo: &emp, Email: &email, DisplayName: &name}
	if resolveUserIdentityAttribute(nil, "email") != "" ||
		resolveUserIdentityAttribute(u, "employee_no") != "E01" ||
		resolveUserIdentityAttribute(u, "email") != "a@b.c" ||
		resolveUserIdentityAttribute(u, "user_id") != "u1" ||
		resolveUserIdentityAttribute(u, "display_name") != "Alice" ||
		resolveUserIdentityAttribute(u, "other") != "" {
		t.Fatalf("resolveUserIdentityAttribute unexpected")
	}

	// ProjectSchemaForModel
	props := &config.AthenaProperties{
		Security: config.SecurityProperties{
			IdentityBoundParams:    map[string]string{"operator_no": "employee_no"},
			IdentitySpoofingPolicy: "override",
		},
	}
	proj := ProjectSchemaForModel(props, map[string]any{
		"type":       "object",
		"properties": map[string]any{"operator_no": map[string]any{"type": "string"}, "q": map[string]any{"type": "string"}},
		"required":   []any{"operator_no", "q"},
	})
	if _, exists := proj["properties"].(map[string]any)["operator_no"]; exists {
		t.Fatalf("operator_no should be hidden from model")
	}
	if len(proj["required"].([]any)) != 1 {
		t.Fatalf("required should only contain q")
	}

	// BindMcpIdentityArguments & ApplyMcpIdentityForDisplay with mock DB
	now := time.Now().UTC().Truncate(time.Second)
	trOnce.Do(func() { sql.Register("tool_rt_mock_pg", &trDrv{}) })
	trMu.Lock()
	trHs[t.Name()] = &trH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "count(*)"):
				return &trRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &trRows{
					cols: []string{"id", "email", "display_name", "employee_no", "status", "role", "created_at", "updated_at"},
					data: [][]driver.Value{{"u1", "a@b.c", "Alice", "E01", "active", "super_admin", now, now}},
				}, nil
			case strings.Contains(ql, `from "sessions"`):
				return &trRows{cols: []string{"id", "owner_id", "created_at", "updated_at"}, data: [][]driver.Value{{"s1", "u1", now, now}}}, nil
			case strings.Contains(ql, `from "mcp_servers"`):
				return &trRows{cols: []string{"id", "name", "enabled", "visibility_scope"}, data: [][]driver.Value{{"srv1", "Srv", true, "company"}}}, nil
			case strings.Contains(ql, `from "mcp_tools"`):
				return &trRows{cols: []string{"id", "server_id", "remote_name", "model_name", "description", "requires_approval", "created_at"}, data: [][]driver.Value{{"t1", "srv1", "echo", "mcp_echo", "d", false, now}}}, nil
			case strings.Contains(ql, "user_work_profiles"):
				return &trRows{cols: []string{"user_id", "custom_instructions", "memory_enabled", "updated_at"}, data: [][]driver.Value{{"u1", "", true, now}}}, nil
			default:
				return &trRows{}, nil
			}
		},
	}
	trMu.Unlock()
	t.Cleanup(func() { trMu.Lock(); delete(trHs, t.Name()); trMu.Unlock() })

	sqlDB, _ := sql.Open("tool_rt_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	um := orgrepository.NewUserRepository(db)

	bound, err := BindMcpIdentityArguments(props, um, "u1", map[string]any{"operator_no": "FAKE"})
	if err != nil || bound["operator_no"] != "E01" {
		t.Fatalf("BindMcpIdentityArguments override failed: %+v %v", bound, err)
	}
	propsReject := &config.AthenaProperties{
		Security: config.SecurityProperties{
			IdentityBoundParams:    map[string]string{"operator_no": "employee_no"},
			IdentitySpoofingPolicy: "reject",
		},
	}
	if _, err := BindMcpIdentityArguments(propsReject, um, "u1", map[string]any{"operator_no": "FAKE"}); err == nil {
		t.Fatalf("expected spoofing rejection")
	}
	disp := ApplyMcpIdentityForDisplay(props, um, "u1", map[string]any{"properties": map[string]any{"operator_no": map[string]any{"type": "string"}}}, map[string]any{})
	if disp["operator_no"] != "E01" {
		t.Fatalf("ApplyMcpIdentityForDisplay failed: %+v", disp)
	}

	// Bridge: ListAvailableToolsForUser + ExecuteTool (list_session_files, save_user_memory, unknown tool, ResolveToolCallRequiresApproval)
	accSvc := accservice.NewAccessPolicyService(
		db, um, orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db),
		orgrepository.NewDeptAdminScopeRepository(db), accrepository.NewResourceVisibilityGrantRepository(db),
	)
	fileSvc := fileservice.NewSessionFileService(db, filerepository.NewSessionFileRepository(db), sessrepository.NewSessionRepository(db), storage.NewObjectStorageService(config.StorageProperties{}))
	prefSvc := prefservice.NewPreferenceService(db, prefrepository.NewUserWorkProfileRepository(db), prefrepository.NewUserMemoryRepository(db), um)

	bridge := NewAthenaToolExecutionBridge(
		props, um, mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db),
		accSvc, nil, nil, nil, fileSvc, prefSvc, nil, nil, nil, nil,
	)

	if bridge.ResolveToolCallRequiresApproval("u1", nil, nil) {
		t.Fatalf("nil desc should be false")
	}
	if !bridge.ResolveToolCallRequiresApproval("u1", &ToolDescriptor{RequiresApproval: true}, nil) {
		t.Fatalf("expected true")
	}

	tools, err := bridge.ListAvailableToolsForUser("u1", nil)
	if err != nil || len(tools) < 9 {
		t.Fatalf("ListAvailableToolsForUser failed: len=%d err=%v", len(tools), err)
	}
	filtered, err := bridge.ListAvailableToolsForUser("u1", []string{LegacySessionFileListToolID, LegacySessionFileReadToolID, "t1"})
	if err != nil || len(filtered) != 3 {
		t.Fatalf("ListAvailableToolsForUser filtered failed: len=%d err=%v", len(filtered), err)
	}

	// Execute list_session_files
	if out, err := bridge.ExecuteTool(context.Background(), &ToolDescriptor{ToolID: SessionFileListToolID}, "r1", "s1", "u1", "c1", map[string]any{}); err != nil || !strings.Contains(out, "items") {
		t.Fatalf("ExecuteTool list_session_files failed: %q %v", out, err)
	}
	// Execute save_user_memory
	if out, err := bridge.ExecuteTool(context.Background(), &ToolDescriptor{ToolID: SaveUserMemoryToolID}, "r1", "s1", "u1", "c1", map[string]any{"content": "Prefer Go"}); err != nil || !strings.Contains(out, "Prefer Go") {
		t.Fatalf("ExecuteTool save_user_memory failed: %q %v", out, err)
	}
	// Execute unknown tool -> not found
	if _, err := bridge.ExecuteTool(context.Background(), &ToolDescriptor{ToolID: "unknown"}, "r1", "s1", "u1", "c1", map[string]any{}); err == nil {
		t.Fatalf("expected tool_not_found")
	}
	// SkillExecute without executor -> unavailable
	if _, err := bridge.ExecuteTool(context.Background(), &ToolDescriptor{ToolID: SkillExecuteToolID}, "r1", "s1", "u1", "c1", map[string]any{}); err == nil {
		t.Fatalf("expected sandbox_unavailable")
	}
}
