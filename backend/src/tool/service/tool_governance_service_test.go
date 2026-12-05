package service

import (
	"strings"
	"testing"
)

func TestApprovalFormatterAndWhitelistProjection(t *testing.T) {
	args := map[string]any{
		"employee_no": "E001",
		"amount":      1500,
		"internal_id": "secret-123",
	}
	labels := map[string]any{
		"employee_no": "员工工号",
		"amount":      "报销金额",
	}
	items, hidden := ProjectWhitelistedArguments(args, labels)
	if len(items) != 2 || hidden != 1 {
		t.Fatalf("expected 2 projected items and 1 hidden, got len=%d hidden=%d", len(items), hidden)
	}
	summary := FormatApprovalSummary("为 {employee_no} 发起金额 {amount} 的报销", "reimburse", args)
	if !strings.Contains(summary, "E001") || !strings.Contains(summary, "1500") {
		t.Fatalf("unexpected summary: %q", summary)
	}
}
