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
	mcprepository "athena-golang/src/mcp/repository"
	orgrepository "athena-golang/src/org/repository"
	secmodel "athena-golang/src/security/model"
	toolmodel "athena-golang/src/tool/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type tsRes struct{ n int64 }

func (r tsRes) LastInsertId() (int64, error) { return 0, nil }
func (r tsRes) RowsAffected() (int64, error) { return r.n, nil }

type tsRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *tsRows) Columns() []string { return r.cols }
func (r *tsRows) Close() error      { return nil }
func (r *tsRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type tsH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	tsOnce sync.Once
	tsMu   sync.Mutex
	tsHs   = map[string]*tsH{}
)

type tsDrv struct{}

func (d *tsDrv) Open(dsn string) (driver.Conn, error) {
	tsMu.Lock()
	h := tsHs[dsn]
	tsMu.Unlock()
	return &tsConn{h: h}, nil
}

type tsConn struct{ h *tsH }

func (c *tsConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *tsConn) Close() error                        { return nil }
func (c *tsConn) Begin() (driver.Tx, error)           { return &tsTx{}, nil }
func (c *tsConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &tsTx{}, nil
}
func (c *tsConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return tsRes{n: 2}, nil
}
func (c *tsConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &tsRows{}, nil
}

type tsTx struct{}

func (t *tsTx) Commit() error   { return nil }
func (t *tsTx) Rollback() error { return nil }

func TestToolGovernanceServiceFull(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	toolFound := true
	srvEnabled := true

	tsOnce.Do(func() { sql.Register("tool_svc_mock_pg", &tsDrv{}) })
	tsMu.Lock()
	tsHs[t.Name()] = &tsH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, `from "users"`):
				return &tsRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"admin1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "mcp_servers"`):
				return &tsRows{cols: []string{"id", "name", "enabled", "visibility_scope"}, data: [][]driver.Value{{"srv1", "Srv1", srvEnabled, "company"}}}, nil
			case strings.Contains(ql, `from "mcp_tools"`):
				if !toolFound {
					return &tsRows{cols: []string{"id"}}, nil
				}
				return &tsRows{
					cols: []string{"id", "server_id", "remote_name", "model_name", "description", "requires_approval", "created_at"},
					data: [][]driver.Value{{"t1", "srv1", "echo", "mcp_echo", "d", false, now}},
				}, nil
			default:
				return &tsRows{}, nil
			}
		},
	}
	tsMu.Unlock()
	t.Cleanup(func() { tsMu.Lock(); delete(tsHs, t.Name()); tsMu.Unlock() })

	sqlDB, _ := sql.Open("tool_svc_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	accSvc := accservice.NewAccessPolicyService(
		db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db),
		accrepository.NewResourceVisibilityGrantRepository(db),
	)
	svc := NewToolGovernanceService(db, mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), accSvc)
	actor := &secmodel.AuthContext{User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}

	// Forbidden checks
	if _, err := svc.ListAdminTools(nil, ""); err == nil {
		t.Fatalf("expected forbidden")
	}
	if _, err := svc.PatchToolMetadata(nil, "t1", nil); err == nil {
		t.Fatalf("expected forbidden")
	}
	if _, err := svc.BatchSetApproval(nil, nil); err == nil {
		t.Fatalf("expected forbidden")
	}
	if _, err := svc.GetAdminTool(nil, "t1"); err == nil {
		t.Fatalf("expected forbidden")
	}

	// ListAdminTools (filtered & unfiltered)
	if res, err := svc.ListAdminTools(actor, ""); err != nil || len(res.Items) != 1 {
		t.Fatalf("ListAdminTools failed: %+v %v", res, err)
	}
	if res, err := svc.ListAdminTools(actor, "other_srv"); err != nil || len(res.Items) != 0 {
		t.Fatalf("ListAdminTools filtered failed: %+v %v", res, err)
	}

	// PatchToolMetadata (valid + invalid result_labels)
	tr := true
	dn, tmpl := "Echo", "Call {q}"
	if res, err := svc.PatchToolMetadata(actor, "t1", &toolmodel.ToolMetadataPatch{
		RequiresApproval:        &tr,
		DisplayName:             &dn,
		ApprovalSummaryTemplate: &tmpl,
		ParameterLabels:         map[string]any{"q": "查询"},
		ResultLabels:            map[string]any{"ans": "结果"},
	}); err != nil || !res.RequiresApproval {
		t.Fatalf("PatchToolMetadata failed: %+v %v", res, err)
	}
	if _, err := svc.PatchToolMetadata(actor, "t1", &toolmodel.ToolMetadataPatch{
		ResultLabels: map[string]any{"": "bad"},
	}); err == nil {
		t.Fatalf("expected metadata invalid")
	}

	// BatchSetApproval (empty + non-empty)
	if res, err := svc.BatchSetApproval(actor, &toolmodel.ToolBatchApprovalRequest{}); err != nil || res.UpdatedCount != 0 {
		t.Fatalf("BatchSetApproval empty failed")
	}
	if res, err := svc.BatchSetApproval(actor, &toolmodel.ToolBatchApprovalRequest{ToolIDs: []string{"t1"}, RequiresApproval: true}); err != nil || res.UpdatedCount != 2 {
		t.Fatalf("BatchSetApproval failed: %+v %v", res, err)
	}

	// ListPublicTools, GetAdminTool, GetPublicTool
	if res, err := svc.ListPublicTools("admin1"); err != nil || len(res.Items) != 1 {
		t.Fatalf("ListPublicTools failed: %+v %v", res, err)
	}
	if res, err := svc.GetAdminTool(actor, "t1"); err != nil || res.ID != "t1" {
		t.Fatalf("GetAdminTool failed: %+v %v", res, err)
	}
	if res, err := svc.GetPublicTool("admin1", "t1"); err != nil || res.ID != "t1" {
		t.Fatalf("GetPublicTool failed: %+v %v", res, err)
	}
	srvEnabled = false
	if _, err := svc.GetPublicTool("admin1", "t1"); err == nil {
		t.Fatalf("expected not found for disabled server")
	}
	toolFound = false
	if _, err := svc.GetAdminTool(actor, "t1"); err == nil {
		t.Fatalf("expected not found")
	}

	// Formatting & projection helpers
	if got := FormatApprovalSummary("", "my_tool", nil); got != "调用工具 my_tool" {
		t.Fatalf("FormatApprovalSummary fallback: %q", got)
	}
	if got := FormatApprovalSummary("Query {q} count {n}", "t", map[string]any{"q": "go", "n": []any{1, 2}}); got != "Query go count 共 2 项" {
		t.Fatalf("FormatApprovalSummary template: %q", got)
	}
	if FormatArgumentValue(nil) != "" || FormatArgumentValue(map[string]any{"a": 1}) != "共 1 个字段" || FormatArgumentValue(42) != "42" {
		t.Fatalf("FormatArgumentValue unexpected")
	}
	if got := SanitizeDisplayText("a\n\t  b\x00cdef", 4); got != "a bc..." {
		t.Fatalf("SanitizeDisplayText = %q", got)
	}
	if items, hidden := ProjectWhitelistedArguments(nil, nil); items != nil || hidden != 0 {
		t.Fatalf("empty args projection unexpected")
	}
	items, hidden := ProjectWhitelistedArguments(map[string]any{"a": "1", "b": "2"}, map[string]any{"a": "标签A", "missing": "M"})
	if len(items) != 1 || items[0].Label != "标签A" || hidden != 1 {
		t.Fatalf("ProjectWhitelistedArguments unexpected: %+v hidden=%d", items, hidden)
	}
	itemsAll, hiddenAll := ProjectWhitelistedArguments(map[string]any{"a": "1"}, nil)
	if len(itemsAll) != 1 || hiddenAll != 0 {
		t.Fatalf("ProjectWhitelistedArguments no labels unexpected")
	}
	// ProjectMCPResult via structuredContent & text content fallback
	r1 := ProjectMCPResult(`{"structuredContent":{"k":"v"}}`, map[string]any{"k": "键"})
	if len(r1["formatted_results"].([]FormattedArgumentItem)) != 1 {
		t.Fatalf("ProjectMCPResult structuredContent failed: %+v", r1)
	}
	r2 := ProjectMCPResult(`{"content":[{"type":"text","text":"{\"k\":\"v2\"}"}]}`, map[string]any{"k": "键"})
	if len(r2["formatted_results"].([]FormattedArgumentItem)) != 1 {
		t.Fatalf("ProjectMCPResult text fallback failed: %+v", r2)
	}
}
