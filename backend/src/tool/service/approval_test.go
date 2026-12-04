package tool

import (
	mcpentity "athena-golang/src/mcp/entity"
	"testing"

	"athena-golang/src/common"
)

func TestRenderApprovalCard(t *testing.T) {
	dn := "发起薪资发放"
	tpl := "向 {department} 的 {count} 名员工发放 {amount} 元"
	m := mcpentity.MCPTool{
		RemoteName:              "issue_payroll",
		DisplayName:             &dn,
		ApprovalSummaryTemplate: &tpl,
		ParameterLabelsJSON: common.JSONMap{
			"department": "部门",
			"count":      "人数",
		},
	}

	proj := RenderApprovalCard(m, map[string]any{
		"department": "研发部",
		"count":      float64(12),
		"amount":     float64(50000),
	})

	if proj.DisplayName != "发起薪资发放" {
		t.Fatalf("unexpected display name: %q", proj.DisplayName)
	}
	wantSummary := "向 研发部 的 12 名员工发放 50000 元"
	if proj.Summary != wantSummary {
		t.Fatalf("got summary %q, want %q", proj.Summary, wantSummary)
	}
	if len(proj.FormattedArguments) != 3 {
		t.Fatalf("expected 3 formatted args, got %d", len(proj.FormattedArguments))
	}
	// 按 key 排序：amount, count, department
	if proj.FormattedArguments[0].Label != "amount" || proj.FormattedArguments[1].Label != "人数" || proj.FormattedArguments[2].Label != "部门" {
		t.Fatalf("unexpected labels: %+v", proj.FormattedArguments)
	}
}
