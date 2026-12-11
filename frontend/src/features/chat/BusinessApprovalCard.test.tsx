import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";

import { BusinessApprovalCard } from "./BusinessApprovalCard";
import { decideRunToolApproval } from "./api";

describe("BusinessApprovalCard sandbox_execute full code review", () => {
  it("preserves indentation/newlines and lets approver expand full untruncated >500-char code", async () => {
    const user = userEvent.setup();
    const onDecision = vi.fn();
    const lines = [
      "def analyze_sales(rows):",
      "    total = 0",
      "    for idx, row in enumerate(rows):",
      "        if row['valid']:",
      "            total += row['amount']",
      "    # " + "a".repeat(520),
      "    summary = {",
      "        'count': len(rows),",
      "        'total': total,",
      "    }",
      "    return summary",
      "",
      "result = analyze_sales([{'valid': True, 'amount': 42}])",
      "print('FINAL_MARKER_LINE_14', result)",
    ];
    const fullScript = lines.join("\n");
    const sha256 = "a1b2c3d4e5f6".padEnd(64, "0");

    render(
      <BusinessApprovalCard
        approval={{
          approval_summary: "在隔离沙盒中运行 python 脚本：统计销售汇总",
          call_id: "call_sbx_long",
          display_name: "沙盒执行脚本",
          formatted_arguments: [
            { key: "runtime", label: "运行环境", value: "python" },
            { key: "purpose", label: "执行目的", value: "统计销售汇总" },
          ],
          hidden_argument_count: 0,
          function_name: "sandbox_execute",
          safe_sandbox_projection: {
            can_approve: true,
            char_count: fullScript.length,
            input_file_ids: ["file_1"],
            line_count: lines.length,
            purpose: "统计销售汇总",
            runtime: "python",
            script: fullScript,
            script_sha256: sha256,
            timeout_seconds: 60,
          },
          safe_skill_projection: null,
          tool_kind: "builtin",
        }}
        busy={false}
        error={null}
        index={0}
        onDecision={onDecision}
        sessionId="sess_1"
        total={1}
      />,
    );

    const expandButton = screen.getByRole("button", {
      name: /展开完整代码（共 14 行）/,
    });
    expect(expandButton).toHaveAttribute("aria-expanded", "false");
    expect(screen.queryByText(/FINAL_MARKER_LINE_14/)).not.toBeInTheDocument();

    await user.click(expandButton);

    const collapseButton = screen.getByRole("button", {
      name: /收起完整代码/,
    });
    expect(collapseButton).toHaveAttribute("aria-expanded", "true");

    const codeElement = screen.getByText(/FINAL_MARKER_LINE_14/);
    expect(codeElement.textContent).toBe(fullScript);
    expect(codeElement.closest("pre")).toHaveClass("whitespace-pre");

    const approveButton = screen.getByRole("button", { name: "确认执行" });
    expect(approveButton).toBeEnabled();
    await user.click(approveButton);
    expect(onDecision).toHaveBeenCalledWith("approve");
  });

  it("fails closed and disables approval when safe_sandbox_projection is missing", () => {
    render(
      <BusinessApprovalCard
        approval={{
          approval_summary: "在隔离沙盒中运行 python 脚本",
          call_id: "call_sbx_missing",
          display_name: "沙盒执行脚本",
          formatted_arguments: [],
          hidden_argument_count: 0,
          function_name: "sandbox_execute",
          safe_sandbox_projection: null,
          safe_skill_projection: null,
          tool_kind: "builtin",
        }}
        busy={false}
        error={null}
        index={0}
        onDecision={vi.fn()}
        sessionId="sess_1"
        total={1}
      />,
    );

    expect(
      screen.getByText(/服务端没有返回完整的待执行脚本与审批签名/),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "安全投影缺失，不可批准" }),
    ).toBeDisabled();
    expect(screen.getByRole("button", { name: "拒绝" })).toBeEnabled();
  });

  it("includes expected_script_sha256 in decideRunToolApproval request body when provided", async () => {
    const fetchSpy = vi
      .spyOn(globalThis, "fetch")
      .mockResolvedValue(
        new Response(JSON.stringify({ id: "run_1", status: "queued" }), {
          headers: { "Content-Type": "application/json" },
          status: 200,
        }),
      );
    try {
      const sha = "deadbeef".repeat(8);
      await decideRunToolApproval(
        "sess_1",
        "run_1",
        "call_sbx_1",
        "req_1",
        "approve",
        sha,
      );
      expect(fetchSpy).toHaveBeenCalledTimes(1);
      const init = fetchSpy.mock.calls[0]?.[1];
      expect(JSON.parse(String(init?.body))).toEqual({
        decision: "approve",
        expected_script_sha256: sha,
        request_id: "req_1",
      });
    } finally {
      fetchSpy.mockRestore();
    }
  });
});
