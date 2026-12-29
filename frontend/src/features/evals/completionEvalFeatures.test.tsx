import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";

import { TEST_ADMIN } from "../../test/adminFixtures";
import { getRequestUrl } from "../../test/fixtures";
import { jsonResponse, renderApp } from "../../test/testUtils";

function requestUrl(input: RequestInfo | URL): URL {
  return new URL(getRequestUrl(input), "http://localhost");
}

const BASE_TRIAL = {
  id: "etrial_1",
  eval_run_id: "erun_1",
  draft_case_id: "ecase_1",
  case_key: "kb_refund_01",
  case_title: "退货政策查询",
  version_case_id: "evc_1",
  trial_index: 1,
  session_id: null,
  run_ids: [],
  status: "completed",
  latency_ms: 100,
  grading_latency_ms: 20,
  input_tokens: 10,
  output_tokens: 5,
  total_cost_usd: 0,
  trajectory_summary: {},
  auto_score: 0.25,
  auto_passed: false,
  human_override_score: null,
  human_override_passed: null,
  final_passed: false,
  error_message: null,
  created_at: "2026-12-10T00:00:00Z",
  finished_at: "2026-12-10T00:00:05Z",
};

function buildFetchMock() {
  let reviewed = false;
  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = requestUrl(input);
    const method = (init?.method ?? "GET").toUpperCase();

    if (url.pathname === "/api/v1/auth/me") {
      return jsonResponse(TEST_ADMIN);
    }
    if (url.pathname === "/api/v1/projects" || url.pathname === "/api/v1/sessions") {
      return jsonResponse({ items: [], total: 0, page: 1, page_size: 20 });
    }
    if (url.pathname === "/api/v1/admin/evals/datasets" && method === "GET") {
      return jsonResponse({
        items: [
          {
            id: "eds_1",
            slug: "smoke-eval",
            name: "核心冒烟集",
            description: "端到端回归",
            latest_version_no: 1,
            draft_dirty: false,
            tags: [],
            created_by: TEST_ADMIN.id,
            created_at: "2026-12-10T00:00:00Z",
            updated_at: "2026-12-10T00:00:00Z",
          },
        ],
        total: 1,
        page: 1,
        page_size: 20,
      });
    }
    if (url.pathname === "/api/v1/admin/evals/datasets/eds_1/cases" && method === "GET") {
      return jsonResponse({ items: [], total: 0 });
    }
    if (url.pathname === "/api/v1/admin/evals/runs" && method === "GET") {
      return jsonResponse({
        items: [
          {
            id: "erun_1",
            name: "Nightly Smoke",
            dataset_id: "eds_1",
            dataset_version_id: "edv_1",
            baseline_run_id: null,
            baseline: false,
            execution_overrides: {},
            judge_config: {},
            trials_per_case: 1,
            budget_config: {},
            status: "completed",
            summary_metrics: { total_trials: 1, completed_trials: 1, passed_trials: 0 },
            trigger_source: "web",
            git_commit: null,
            triggered_by: TEST_ADMIN.id,
            started_at: "2026-12-10T00:00:00Z",
            finished_at: "2026-12-10T00:00:05Z",
            created_at: "2026-12-10T00:00:00Z",
            updated_at: "2026-12-10T00:00:05Z",
          },
        ],
        total: 1,
        page: 1,
        page_size: 20,
      });
    }
    if (url.pathname === "/api/v1/admin/evals/runs/erun_1/trials" && method === "GET") {
      return jsonResponse({
        items: [
          {
            ...BASE_TRIAL,
            human_override_passed: reviewed ? true : null,
            human_override_score: reviewed ? 0.8 : null,
            final_passed: reviewed ? true : false,
          },
        ],
        total: 1,
        page: 1,
        page_size: 50,
      });
    }
    if (url.pathname === "/api/v1/admin/evals/trials/etrial_1" && method === "GET") {
      return jsonResponse({
        trial: {
          ...BASE_TRIAL,
          human_override_passed: reviewed ? true : null,
          human_override_score: reviewed ? 0.8 : null,
          final_passed: reviewed ? true : false,
        },
        messages: [],
        tool_calls: [],
        grader_results: [],
      });
    }
    if (url.pathname === "/api/v1/admin/evals/trials/etrial_1/review" && method === "POST") {
      const body = JSON.parse(String(init?.body)) as {
        passed: boolean;
        score?: number;
        reasoning?: string;
      };
      expect(body).toEqual({ passed: true, score: 0.8, reasoning: "人工确认通过" });
      reviewed = true;
      return jsonResponse({
        trial: {
          ...BASE_TRIAL,
          human_override_passed: true,
          human_override_score: 0.8,
          final_passed: true,
        },
        messages: [],
        tool_calls: [],
        grader_results: [],
      });
    }
    if (
      url.pathname === "/api/v1/admin/evals/sessions/ses_123/import-preview" &&
      method === "GET"
    ) {
      return jsonResponse({
        session_id: "ses_123",
        suggested_case_key: "sess_abc",
        suggested_title: "线上会话导入",
        context_setup: {},
        turns: [{ role: "user", content: "帮我查订单" }],
        suggested_tool_mocks: [{ tool_name: "lookup_order" }],
        suggested_graders: [{ type: "rule", rule: "tool_called" }],
        preview_messages: [],
        observed_tools: ["lookup_order"],
        redactions: [{ type: "email", placeholder: "[REDACTED_EMAIL]", count: 1 }],
      });
    }
    if (
      url.pathname ===
        "/api/v1/admin/evals/datasets/eds_1/cases/import-session" &&
      method === "POST"
    ) {
      const body = JSON.parse(String(init?.body)) as Record<string, unknown>;
      expect(body).toMatchObject({
        session_id: "ses_123",
        case_key: "sess_abc",
        apply_redaction: true,
      });
      return jsonResponse(
        {
          eval_case: {
            id: "ecase_imported",
            dataset_id: "eds_1",
            case_key: "sess_abc",
            title: "线上会话导入",
            category: "production_import",
            severity: "normal",
            enabled: true,
            context_setup: {},
            turns: [{ role: "user", content: "帮我查订单" }],
            tool_mocks: [],
            approval_policy: {},
            graders: [],
            source_session_id: "ses_123",
            sort_order: 0,
            created_at: "2026-12-10T00:00:00Z",
            updated_at: "2026-12-10T00:00:00Z",
          },
          redactions: [],
        },
        201,
      );
    }
    return jsonResponse({}, 404);
  });
  return fetchMock;
}

describe("AdminEvalsPage completion features", () => {
  it("submits a human review from the trial detail panel", async () => {
    vi.stubGlobal("fetch", buildFetchMock());
    renderApp(["/admin/evals"]);

    expect(await screen.findByText("核心冒烟集")).toBeInTheDocument();
    const user = userEvent.setup();
    await user.click(screen.getByRole("tab", { name: "实验运行与报告" }));
    expect(await screen.findByText("Nightly Smoke")).toBeInTheDocument();
    await user.click(screen.getByText("Nightly Smoke"));
    await user.click(await screen.findByText("退货政策查询"));

    expect(await screen.findByText("尚未人工复核")).toBeInTheDocument();
    await user.type(screen.getByLabelText("人工复核分数"), "0.8");
    await user.type(screen.getByLabelText("人工复核理由"), "人工确认通过");
    await user.click(screen.getByRole("button", { name: "复核通过" }));

    expect(await screen.findByText("已复核：通过（0.8）")).toBeInTheDocument();
  });

  it("previews and imports a redacted session as a dataset case", async () => {
    const fetchMock = buildFetchMock();
    vi.stubGlobal("fetch", fetchMock);
    renderApp(["/admin/evals"]);

    expect(await screen.findByText("核心冒烟集")).toBeInTheDocument();
    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: "导入会话" }));
    const dialog = screen.getByRole("dialog", { name: "从线上会话导入用例" });
    await user.type(within(dialog).getByLabelText("会话 ID"), "ses_123");
    await user.click(within(dialog).getByRole("button", { name: "预览" }));

    expect(await within(dialog).findByText("sess_abc")).toBeInTheDocument();
    expect(within(dialog).getByText(/email×1/)).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "确认导入" }));

    await waitFor(() => {
      const posted = fetchMock.mock.calls.some(([input, init]) => {
        const path = requestUrl(input).pathname;
        return (
          path === "/api/v1/admin/evals/datasets/eds_1/cases/import-session" &&
          (init?.method ?? "GET").toUpperCase() === "POST"
        );
      });
      expect(posted).toBe(true);
    });
    await waitFor(() => {
      expect(
        screen.queryByRole("dialog", { name: "从线上会话导入用例" }),
      ).not.toBeInTheDocument();
    });
  });

  it("shows validation error when human review score is out of range", async () => {
    const fetchMock = buildFetchMock();
    vi.stubGlobal("fetch", fetchMock);
    renderApp(["/admin/evals"]);

    expect(await screen.findByText("核心冒烟集")).toBeInTheDocument();
    const user = userEvent.setup();
    await user.click(screen.getByRole("tab", { name: "实验运行与报告" }));
    expect(await screen.findByText("Nightly Smoke")).toBeInTheDocument();
    await user.click(screen.getByText("Nightly Smoke"));
    await user.click(await screen.findByText("退货政策查询"));

    await user.type(await screen.findByLabelText("人工复核分数"), "1.5");
    await user.click(screen.getByRole("button", { name: "复核通过" }));

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "分数须为 0 到 1 之间的数字。",
    );
    const posted = fetchMock.mock.calls.some(([input, init]) => {
      const path = requestUrl(input).pathname;
      return (
        path.endsWith("/review") &&
        (init?.method ?? "GET").toUpperCase() === "POST"
      );
    });
    expect(posted).toBe(false);
  });

  it("shows error message when human review submission fails", async () => {
    const baseFetch = buildFetchMock();
    let reviewFailedOnce = false;
    vi.stubGlobal("fetch", async (input: RequestInfo | URL, init?: RequestInit) => {
      const path = requestUrl(input).pathname;
      if (
        path.endsWith("/review") &&
        (init?.method ?? "GET").toUpperCase() === "POST"
      ) {
        reviewFailedOnce = true;
        return jsonResponse({ detail: "eval_trial_not_terminal" }, 409);
      }
      return baseFetch(input, init);
    });
    renderApp(["/admin/evals"]);

    expect(await screen.findByText("核心冒烟集")).toBeInTheDocument();
    const user = userEvent.setup();
    await user.click(screen.getByRole("tab", { name: "实验运行与报告" }));
    expect(await screen.findByText("Nightly Smoke")).toBeInTheDocument();
    await user.click(screen.getByText("Nightly Smoke"));
    await user.click(await screen.findByText("退货政策查询"));

    await user.click(await screen.findByRole("button", { name: "复核不通过" }));
    await waitFor(() => {
      expect(reviewFailedOnce).toBe(true);
    });
    expect(
      await screen.findByText("该 Trial 尚未执行完成，暂不可提交人工复核。"),
    ).toBeInTheDocument();
  });
});
