package runtime

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"
	"unsafe"

	accrepository "athena-golang/src/access/repository"
	accservice "athena-golang/src/access/service"
	"athena-golang/src/config"
	"athena-golang/src/config/typehandler"
	mcpclient "athena-golang/src/mcp/client"
	mcpentity "athena-golang/src/mcp/entity"
	mcprepository "athena-golang/src/mcp/repository"
	mcpservice "athena-golang/src/mcp/service"
	orgentity "athena-golang/src/org/entity"
	orgrepository "athena-golang/src/org/repository"
	skillrepository "athena-golang/src/skill/repository"
	skillservice "athena-golang/src/skill/service"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type trFinRes struct{ n int64 }

func (r trFinRes) LastInsertId() (int64, error) { return 0, nil }
func (r trFinRes) RowsAffected() (int64, error) { return r.n, nil }

type trFinRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *trFinRows) Columns() []string { return r.cols }
func (r *trFinRows) Close() error      { return nil }
func (r *trFinRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

var (
	trFinOnce sync.Once
	trFinMu   sync.Mutex
	trFinHs   = map[string]func(string) (driver.Rows, error){}
)

type trFinDrv struct{}

func (d *trFinDrv) Open(dsn string) (driver.Conn, error) {
	trFinMu.Lock()
	fn := trFinHs[dsn]
	trFinMu.Unlock()
	return &trFinConn{fn: fn}, nil
}

type trFinConn struct{ fn func(string) (driver.Rows, error) }

func (c *trFinConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *trFinConn) Close() error                        { return nil }
func (c *trFinConn) Begin() (driver.Tx, error)           { return &trFinTx{}, nil }
func (c *trFinConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &trFinTx{}, nil
}
func (c *trFinConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return trFinRes{n: 1}, nil
}
func (c *trFinConn) QueryContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Rows, error) {
	if c.fn != nil {
		return c.fn(q)
	}
	return &trFinRows{}, nil
}

type trFinTx struct{}

func (t *trFinTx) Commit() error   { return nil }
func (t *trFinTx) Rollback() error { return nil }

type trFinRT func(*http.Request) (*http.Response, error)

func (f trFinRT) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestToolExecutionBridgeFinalBranches(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)

	// 1. ValidateToolArguments / normalizeSchemaForValidation / translateSchemaValidationError edges
	if err := ValidateToolArguments(nil, nil); err != nil {
		t.Fatalf("expected nil on empty schema: %v", err)
	}
	if err := ValidateToolArguments(map[string]any{"type": "object"}, nil); err != nil {
		t.Fatalf("expected nil on nil args: %v", err)
	}
	deep := map[string]any{"$ref": "https://external/schema.json", "arr": []any{map[string]any{"a": 1}}}
	cur := deep
	for i := 0; i < 28; i++ {
		next := map[string]any{}
		cur["nested"] = next
		cur = next
	}
	_ = normalizeSchemaForValidation(deep, 0)
	if translateSchemaValidationError(nil) != "" {
		t.Fatal("expected empty on nil err")
	}
	if !strings.HasSuffix(translateSchemaValidationError(errors.New(strings.Repeat("x", 350))), "...") {
		t.Fatal("expected truncated validation error")
	}
	if translateSchemaValidationError(errors.New("   ")) == "" {
		t.Fatal("expected fallback message")
	}

	// 2. resolveUserIdentityAttribute & ProjectSchemaForModel nil/empty
	emp, email, dname := "E001", "a@b.com", "Alice"
	u := &orgentity.UserEntity{ID: "u1", EmployeeNo: &emp, Email: &email, DisplayName: &dname}
	if resolveUserIdentityAttribute(nil, "user_id") != "" ||
		resolveUserIdentityAttribute(u, "employee_no") != "E001" ||
		resolveUserIdentityAttribute(u, "email") != "a@b.com" ||
		resolveUserIdentityAttribute(u, "user_id") != "u1" ||
		resolveUserIdentityAttribute(u, "display_name") != "Alice" ||
		resolveUserIdentityAttribute(u, "unknown") != "" {
		t.Fatal("resolveUserIdentityAttribute unexpected")
	}
	if ProjectSchemaForModel(nil, map[string]any{"a": 1}) == nil {
		t.Fatal("ProjectSchemaForModel nil props unexpected")
	}

	// 3. DB-backed BindMcpIdentityArgumentsWithSchema (reject spoofing) + ApplyMcpIdentityForDisplay + ExecuteToolWithKnowledgeBases branches
	trFinOnce.Do(func() { sql.Register("tool_rt_final_pg", &trFinDrv{}) })
	trFinMu.Lock()
	trFinHs[t.Name()] = func(q string) (driver.Rows, error) {
		ql := strings.ToLower(q)
		switch {
		case strings.Contains(ql, `from "users"`):
			return &trFinRows{
				cols: []string{"id", "employee_no", "email", "display_name", "role", "status"},
				data: [][]driver.Value{{"u1", "E001", "a@b.com", "Alice", "super_admin", "active"}},
			}, nil
		case strings.Contains(ql, `from "skills"`):
			return &trFinRows{
				cols: []string{"id", "slug", "scope", "current_version_id", "enabled", "script_requires_approval", "format", "created_at", "updated_at"},
				data: [][]driver.Value{{"sk1", "demo", "company", "v1", true, true, "package", now, now}},
			}, nil
		case strings.Contains(ql, `from "skill_versions"`):
			return &trFinRows{
				cols: []string{"id", "skill_id", "ordinal", "guide", "manifest", "object_key", "created_at"},
				data: [][]driver.Value{{"v1", "sk1", int64(1), "Guide", `{"name":"Demo"}`, nil, now}},
			}, nil
		default:
			return &trFinRows{cols: []string{"id"}}, nil
		}
	}
	trFinMu.Unlock()
	t.Cleanup(func() { trFinMu.Lock(); delete(trFinHs, t.Name()); trFinMu.Unlock() })

	sqlDB, _ := sql.Open("tool_rt_final_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	um := orgrepository.NewUserRepository(db)
	accSvc := accservice.NewAccessPolicyService(db, um, orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db), accrepository.NewResourceVisibilityGrantRepository(db))
	skillSvc := skillservice.NewSkillService(db, skillrepository.NewSkillRepository(db), skillrepository.NewSkillVersionRepository(db), skillrepository.NewSkillExecutionRepository(db), accSvc, nil)

	props := &config.AthenaProperties{}
	props.Security.IdentityBoundParams = map[string]string{"operator_no": "employee_no"}
	props.Security.IdentitySpoofingPolicy = "reject"
	props.Workers.Run.ToolTimeoutSeconds = 5

	schema := map[string]any{"type": "object", "properties": map[string]any{"operator_no": map[string]any{"type": "string"}, "q": map[string]any{"type": "string"}}}
	if _, err := BindMcpIdentityArgumentsWithSchema(props, um, "u1", schema, map[string]any{"operator_no": "FAKE"}); err == nil {
		t.Fatal("expected mcp_identity_spoofing_rejected")
	}
	disp := ApplyMcpIdentityForDisplay(props, um, "u1", schema, map[string]any{"q": "hi"})
	if disp["operator_no"] != "E001" {
		t.Fatalf("expected E001 injected for display, got %+v", disp)
	}
	if ApplyMcpIdentityForDisplay(nil, nil, "u1", schema, map[string]any{"q": "hi"})["q"] != "hi" {
		t.Fatal("ApplyMcpIdentityForDisplay nil props failed")
	}

	// Mock MCP transport returning isError=true
	tc := mcpclient.NewMcpTransportClient(config.MCPProperties{})
	hcField := reflect.ValueOf(tc).Elem().FieldByName("httpClient")
	*(**http.Client)(unsafe.Pointer(hcField.UnsafeAddr())) = &http.Client{
		Transport: trFinRT(func(r *http.Request) (*http.Response, error) {
			raw, _ := io.ReadAll(r.Body)
			var req map[string]any
			_ = json.Unmarshal(raw, &req)
			h := http.Header{"Content-Type": []string{"application/json"}}
			switch req["method"] {
			case "initialize":
				return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"jsonrpc":"2.0","id":1,"result":{"capabilities":{"tools":{}}}}`))}, nil
			case "notifications/initialized":
				return &http.Response{StatusCode: 202, Header: h, Body: io.NopCloser(strings.NewReader(""))}, nil
			case "tools/call":
				return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"jsonrpc":"2.0","id":2,"result":{"isError":true}}`))}, nil
			}
			return &http.Response{StatusCode: 500, Header: h, Body: io.NopCloser(strings.NewReader(""))}, nil
		}),
	}
	mcpSvc := mcpservice.NewMcpService(db, mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), accSvc, tc, nil)
	bridge := NewAthenaToolExecutionBridge(props, um, mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), accSvc, mcpSvc, tc, nil, nil, nil, skillSvc, nil, nil, nil)

	// MCP tool returning isError=true
	mcpDesc := &ToolDescriptor{
		Source: "mcp",
		McpServer: &mcpentity.McpServerEntity{
			ID: "srv1", Transport: "streamable_http", ConfigJSON: typehandler.JSONMap{"url": "https://mcp.local/rpc"},
		},
		McpTool: &mcpentity.McpToolEntity{
			ID: "t1", RemoteName: "echo", InputSchemaJSON: typehandler.JSONMap{"type": "object", "properties": map[string]any{"q": map[string]any{"type": "string"}}},
		},
	}
	if _, err := bridge.ExecuteToolWithKnowledgeBases(context.Background(), mcpDesc, "r1", "s1", "u1", "c1", map[string]any{"q": "hi"}, nil); err == nil {
		t.Fatal("expected mcp_tool_error")
	}

	// SkillLoad not found
	if _, err := bridge.ExecuteTool(context.Background(), &ToolDescriptor{ToolID: SkillLoadToolID}, "r1", "s1", "u1", "c1", map[string]any{"slug": "missing"}); err == nil {
		t.Fatal("expected skill_not_found")
	}
	// SkillReadResource: package missing (object_key nil) & skill_not_found
	if _, err := bridge.ExecuteTool(context.Background(), &ToolDescriptor{ToolID: SkillReadResourceTool}, "r1", "s1", "u1", "c1", map[string]any{"slug": "demo", "path": "a.txt"}); err == nil {
		t.Fatal("expected skill_package_missing")
	}
	if _, err := bridge.ExecuteTool(context.Background(), &ToolDescriptor{ToolID: SkillReadResourceTool}, "r1", "s1", "u1", "c1", map[string]any{"slug": "missing", "path": "a.txt"}); err == nil {
		t.Fatal("expected skill_not_found")
	}
	// SkillExecute: nil skillScriptExecutor -> sandbox_unavailable
	if _, err := bridge.ExecuteTool(context.Background(), &ToolDescriptor{ToolID: SkillExecuteToolID}, "r1", "s1", "u1", "c1", map[string]any{"slug": "demo", "script_path": "a.py"}); err == nil {
		t.Fatal("expected sandbox_unavailable")
	}
	// Unknown tool ID -> tool_not_found
	if _, err := bridge.ExecuteTool(context.Background(), &ToolDescriptor{ToolID: "unknown_tool"}, "r1", "s1", "u1", "c1", nil); err == nil {
		t.Fatal("expected tool_not_found")
	}
	// ResolveToolCallRequiresApproval nil desc & skill_execute
	if bridge.ResolveToolCallRequiresApproval("u1", nil, nil) {
		t.Fatal("expected false on nil desc")
	}
	if !bridge.ResolveToolCallRequiresApproval("u1", &ToolDescriptor{ToolID: SkillExecuteToolID}, map[string]any{"slug": "demo"}) {
		t.Fatal("expected true for demo skill")
	}
}
