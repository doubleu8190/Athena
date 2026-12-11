import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";

import { TEST_ADMIN } from "../../test/adminFixtures";
import { getRequestUrl } from "../../test/fixtures";
import { jsonResponse, renderApp } from "../../test/testUtils";

function requestUrl(input: RequestInfo | URL): URL {
  return new URL(getRequestUrl(input), "http://localhost");
}

describe("AdminEvalsPage", () => {
  it("renders datasets, cases, and runs report view", async () => {
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = requestUrl(input);
      const method = (init?.method ?? "GET").toUpperCase();

      if (url.pathname === "/api/v1/auth/me") {
        return jsonResponse(TEST_ADMIN);
      }
      if (url.pathname === "/api/v1/projects") {
        return jsonResponse({ items: [], total: 0, page: 1, page_size: 20 });
      }
      if (url.pathname === "/api/v1/sessions") {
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
              tags: ["smoke"],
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
        return jsonResponse({
          items: [
            {
              id: "ecase_1",
              dataset_id: "eds_1",
              case_key: "kb_refund_01",
              title: "退货政策查询",
              category: "rag",
              severity: "critical",
              enabled: true,
              context_setup: {},
              turns: [{ role: "user", content: "超过15天还能退货吗？" }],
              tool_mocks: [],
              approval_policy: {},
              graders: [{ type: "rule", name: "kw", rule: "contains_keywords" }],
              source_session_id: null,
              sort_order: 0,
              created_at: "2026-12-10T00:00:00Z",
              updated_at: "2026-12-10T00:00:00Z",
            },
          ],
          total: 1,
        });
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
              is_baseline: false,
              target_config: {},
              judge_config: {},
              trials_per_case: 1,
              budget_config: {},
              status: "COMPLETED",
              summary_metrics: {
                total_trials: 1,
                completed_trials: 1,
                passed_trials: 1,
                failed_trials: 0,
                pass_rate: 1.0,
                case_pass_at_k: 1.0,
                case_pass_pow_k: 1.0,
                p95_latency_ms: 1200,
              },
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
              id: "etrial_1",
              eval_run_id: "erun_1",
              case_id: "ecase_1",
              case_key: "kb_refund_01",
              case_title: "退货政策查询",
              version_case_id: "evc_1",
              trial_index: 1,
              session_id: "sess_eval_1",
              run_ids: ["run_1"],
              status: "COMPLETED",
              latency_ms: 1200,
              input_tokens: 100,
              output_tokens: 50,
              total_cost_usd: 0.0012,
              trajectory_summary: {},
              auto_score: 0.5,
              auto_passed: false,
              human_override_score: null,
              human_override_passed: null,
              final_passed: false,
              error_message: null,
              created_at: "2026-12-10T00:00:00Z",
              finished_at: "2026-12-10T00:00:05Z",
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
            id: "etrial_1",
            eval_run_id: "erun_1",
            case_id: "ecase_1",
            case_key: "kb_refund_01",
            case_title: "退货政策查询",
            version_case_id: "evc_1",
            trial_index: 1,
            session_id: "sess_eval_1",
            run_ids: ["run_1"],
            status: "COMPLETED",
            latency_ms: 1200,
            input_tokens: 100,
            output_tokens: 50,
            total_cost_usd: 0.0012,
            trajectory_summary: {},
            auto_score: 0.5,
            auto_passed: false,
            human_override_score: null,
            human_override_passed: null,
            final_passed: false,
            error_message: null,
            created_at: "2026-12-10T00:00:00Z",
            finished_at: "2026-12-10T00:00:05Z",
          },
          messages: [
            {
              id: "msg_1",
              role: "user",
              content: "超过15天还能退货吗？",
              sequence: 1,
              created_at: "2026-12-10T00:00:00Z",
            },
          ],
          tool_calls: [],
          grader_results: [],
        });
      }
      if (
        url.pathname === "/api/v1/admin/evals/trials/etrial_1/human-review" &&
        method === "POST"
      ) {
        return jsonResponse({
          trial: {
            id: "etrial_1",
            eval_run_id: "erun_1",
            case_id: "ecase_1",
            case_key: "kb_refund_01",
            case_title: "退货政策查询",
            version_case_id: "evc_1",
            trial_index: 1,
            session_id: "sess_eval_1",
            run_ids: ["run_1"],
            status: "COMPLETED",
            latency_ms: 1200,
            input_tokens: 100,
            output_tokens: 50,
            total_cost_usd: 0.0012,
            trajectory_summary: {},
            auto_score: 0.5,
            auto_passed: false,
            human_override_score: 0.9,
            human_override_passed: true,
            final_passed: true,
            error_message: null,
            created_at: "2026-12-10T00:00:00Z",
            finished_at: "2026-12-10T00:00:05Z",
          },
          messages: [],
          tool_calls: [],
          grader_results: [
            {
              id: "escore_h1",
              trial_id: "etrial_1",
              grader_name: "human_review",
              grader_type: "human",
              score: 0.9,
              max_score: 1.0,
              passed: true,
              reasoning: "人工复核通过",
              evidence: {},
              judge_model_id: null,
              reviewer_id: TEST_ADMIN.id,
              created_at: "2026-12-10T00:01:00Z",
            },
          ],
        });
      }
      if (url.pathname === "/api/v1/admin/evals/sessions/preview" && method === "POST") {
        return jsonResponse({
          session_id: "sess_prod_1",
          suggested_case_key: "sess_prod_1",
          suggested_title: "客户 [REDACTED_PHONE] 咨询",
          context_setup: {},
          turns: [{ role: "user", content: "我的手机号是 [REDACTED_PHONE]" }],
          suggested_graders: [],
          preview_messages: [],
          observed_tools: ["knowledge_search"],
          redactions: [
            { type: "cn_phone", placeholder: "[REDACTED_PHONE]", count: 1 },
          ],
        });
      }
      if (
        url.pathname === "/api/v1/admin/evals/datasets/eds_1/import-session" &&
        method === "POST"
      ) {
        return jsonResponse(
          {
            eval_case: {
              id: "ecase_2",
              dataset_id: "eds_1",
              case_key: "sess_prod_1",
              title: "客户 [REDACTED_PHONE] 咨询",
              category: "production_import",
              severity: "normal",
              enabled: true,
              context_setup: {},
              turns: [{ role: "user", content: "我的手机号是 [REDACTED_PHONE]" }],
              tool_mocks: [],
              approval_policy: {},
              graders: [],
              source_session_id: "sess_prod_1",
              sort_order: 0,
              created_at: "2026-12-10T00:00:00Z",
              updated_at: "2026-12-10T00:00:00Z",
            },
            redactions: [
              { type: "cn_phone", placeholder: "[REDACTED_PHONE]", count: 1 },
            ],
          },
          201,
        );
      }
      if (url.pathname === "/api/v1/admin/evals/reports/cost" && method === "GET") {
        return jsonResponse({
          days: 30,
          dataset_id: null,
          run_count: 2,
          trial_count: 5,
          total_input_tokens: 1000,
          total_output_tokens: 500,
          total_tokens: 1500,
          total_cost_usd: 0.025,
          avg_cost_per_run_usd: 0.0125,
          avg_tokens_per_trial: 300,
          daily: [
            {
              date: "2026-12-10",
              run_count: 2,
              trial_count: 5,
              input_tokens: 1000,
              output_tokens: 500,
              total_cost_usd: 0.025,
              pass_rate: 0.8,
            },
          ],
          by_dataset: [
            {
              dataset_id: "eds_1",
              dataset_name: "核心冒烟集",
              run_count: 2,
              trial_count: 5,
              input_tokens: 1000,
              output_tokens: 500,
              total_cost_usd: 0.025,
            },
          ],
        });
      }
      return jsonResponse({}, 404);
    });
    vi.stubGlobal("fetch", fetchMock);

    renderApp(["/admin/evals"]);

    expect(
      await screen.findByRole("heading", { level: 1, name: "评测系统" }),
    ).toBeInTheDocument();
    expect(await screen.findByText("核心冒烟集")).toBeInTheDocument();
    expect(await screen.findByText("退货政策查询")).toBeInTheDocument();

    const user = userEvent.setup();

    // 1. 测试从线上会话脱敏导入弹窗
    await user.click(screen.getByRole("button", { name: "从会话导入" }));
    await user.type(screen.getByPlaceholderText("例如: sess_01..."), "sess_prod_1");
    await user.click(screen.getByRole("button", { name: "拉取并脱敏预览" }));
    expect(await screen.findByText("cn_phone x1")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "导入为用例" }));

    // 2. 切换到实验运行与报告，测试 Trial 详情人工复核
    await user.click(screen.getByRole("button", { name: "实验运行与报告" }));

    expect(await screen.findByText("Nightly Smoke")).toBeInTheDocument();
    await waitFor(() => {
      expect(screen.getByText("100.0%")).toBeInTheDocument();
    });

    await user.click(await screen.findByText("退货政策查询"));
    expect(await screen.findByText("人工复核与校准")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "判定通过" }));
    await user.click(screen.getByRole("button", { name: "提交人工复核" }));
    expect(
      await screen.findByText("人工复核已保存，并已更新 Judge 一致率统计。"),
    ).toBeInTheDocument();

    // 3. 切换到成本与校准报表 Tab
    await user.click(screen.getByRole("button", { name: "成本与校准报表" }));
    expect(await screen.findByText("评测成本与消耗报表")).toBeInTheDocument();
    expect(await screen.findByText("2026-12-10")).toBeInTheDocument();
    expect(screen.getAllByText("1,500").length).toBeGreaterThan(0);
  });
});
