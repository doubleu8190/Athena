import { screen, waitFor, within } from "@testing-library/react";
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
    let baselineEnabled = false;
    const metrics = {
      case_key: "kb_refund_01",
      title: "退货政策查询",
      samples: 2,
      pass_rate: 1,
      pass_at_k: true,
      pass_pow_k: true,
      mean_score: 1,
      mean_latency_ms: 1200,
      mean_tokens: 150,
    };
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
              baseline: baselineEnabled,
              execution_overrides: {},
              judge_config: {},
              trials_per_case: 1,
              budget_config: {},
              status: "completed",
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
            {
              id: "erun_2",
              name: "上次实验",
              dataset_id: "eds_1",
              status: "completed",
              trials_per_case: 2,
              created_at: "2026-12-09T00:00:00Z",
              summary_metrics: {},
            },
          ],
          total: 2,
          page: 1,
          page_size: 20,
        });
      }
      if (url.pathname === "/api/v1/admin/evals/runs/erun_1/baseline" && method === "POST") {
        baselineEnabled = JSON.parse(String(init?.body)).enabled;
        return jsonResponse({ id: "erun_1", baseline: baselineEnabled });
      }
      if (url.pathname === "/api/v1/admin/evals/runs/erun_1/diff") {
        expect(url.searchParams.get("baseline")).toBe("erun_2");
        return jsonResponse({
          run_id: "erun_1",
          baseline_run_id: "erun_2",
          cases: [
            { case_id: "c1", change: "REGRESSED", baseline: metrics, current: { ...metrics, pass_rate: 0 } },
            { case_id: "c2", change: "PASSING", baseline: metrics, current: { ...metrics, title: "稳定用例" } },
          ],
        });
      }
      if (url.pathname === "/api/v1/admin/evals/runs/erun_1/trials" && method === "GET") {
        return jsonResponse({
          items: [
            {
              id: "etrial_1",
              eval_run_id: "erun_1",
              draft_case_id: "ecase_1",
              case_key: "kb_refund_01",
              case_title: "退货政策查询",
              version_case_id: "evc_1",
              trial_index: 1,
              session_id: "sess_eval_1",
              run_ids: ["run_1"],
              status: "completed",
              latency_ms: 1200,
              grading_latency_ms: 340,
              input_tokens: 100,
              output_tokens: 50,
              total_cost_usd: 0,
              trajectory_summary: {},
              auto_score: 1.0,
              auto_passed: true,
              human_override_score: null,
              human_override_passed: null,
              final_passed: true,
              error_message: null,
              created_at: "2026-12-10T00:00:00Z",
              finished_at: "2026-12-10T00:00:05Z",
            },
            {
              id: "etrial_2",
              eval_run_id: "erun_1",
              draft_case_id: "ecase_1",
              case_key: "kb_refund_01",
              case_title: "退货政策查询",
              version_case_id: "evc_1",
              trial_index: 2,
              session_id: "sess_eval_2",
              run_ids: ["run_2"],
              status: "awaiting_grading",
              latency_ms: 850,
              grading_latency_ms: null,
              input_tokens: 80,
              output_tokens: 30,
              total_cost_usd: 0,
              trajectory_summary: {},
              auto_score: null,
              auto_passed: null,
              human_override_score: null,
              human_override_passed: null,
              final_passed: null,
              error_message: null,
              created_at: "2026-12-10T00:00:01Z",
              finished_at: null,
            },
          ],
          total: 2,
          page: 1,
          page_size: 50,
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

    await user.click(screen.getByRole("button", { name: "添加用例" }));
    const caseDialog = screen.getByRole("dialog", { name: "添加测试用例" });
    const severitySelect = within(caseDialog).getByRole("combobox", {
      name: "严重度",
    });
    expect(severitySelect).toHaveTextContent("normal");
    await user.click(severitySelect);
    await user.click(screen.getByRole("option", { name: "critical" }));
    expect(severitySelect).toHaveTextContent("critical");
    await user.click(within(caseDialog).getByRole("button", { name: "取消" }));
    await waitFor(() => {
      expect(
        screen.queryByRole("dialog", { name: "添加测试用例" }),
      ).not.toBeInTheDocument();
    });

    await user.click(screen.getByRole("button", { name: "发起评测" }));
    const runDialog = screen.getByRole("dialog", { name: "发起评测实验" });
    expect(
      within(runDialog).getByRole("combobox", { name: "评测集" }),
    ).toHaveTextContent("核心冒烟集 (v1)");
    const modeSelect = within(runDialog).getByRole("combobox", {
      name: "外部 MCP 工具执行模式",
    });
    expect(modeSelect).toHaveTextContent("默认服务配置（推荐 MOCK_EXTERNAL）");
    await user.click(modeSelect);
    await user.click(
      screen.getByRole("option", { name: /READ_ONLY_LIVE（仅只读/ }),
    );
    expect(modeSelect).toHaveTextContent("READ_ONLY_LIVE");
    await user.click(within(runDialog).getByRole("button", { name: "取消" }));
    await waitFor(() => {
      expect(
        screen.queryByRole("dialog", { name: "发起评测实验" }),
      ).not.toBeInTheDocument();
    });

    await user.click(screen.getByRole("tab", { name: "实验运行与报告" }));

    expect(await screen.findByText("Nightly Smoke")).toBeInTheDocument();
    expect(await screen.findByText("待评判")).toBeInTheDocument();
    expect(screen.getByText(/评判耗时: 340 ms/)).toBeInTheDocument();
    await waitFor(() => {
      expect(screen.getByText("100.0%")).toBeInTheDocument();
    });

    const baselineSelect = screen.getByRole("combobox", { name: "对比基线" });
    await user.click(baselineSelect);
    await user.click(screen.getByRole("option", { name: "上次实验" }));
    expect(await screen.findByText("通过率下降")).toBeInTheDocument();
    expect(screen.getByText("稳定用例")).toBeInTheDocument();
    await user.click(screen.getByRole("checkbox", { name: "只看回归" }));
    expect(screen.queryByText("稳定用例")).toBeNull();

    await user.click(baselineSelect);
    await user.click(screen.getByRole("option", { name: "不对比" }));
    expect(baselineSelect).toHaveTextContent("选择实验");
    expect(screen.queryByText("通过率下降")).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "设为推荐基线" }));
    expect(await screen.findByRole("button", { name: "取消推荐基线" })).toBeInTheDocument();
  });

  it("auto-selects and lists an older recommended baseline outside the 100-run page", async () => {
    const metrics = {
      case_key: "kb_refund_01",
      title: "退货政策查询",
      samples: 1,
      pass_rate: 1,
      pass_at_k: true,
      pass_pow_k: true,
      mean_score: 1,
      mean_latency_ms: 900,
      mean_tokens: 120,
    };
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
        return jsonResponse({ items: [], total: 0, page: 1, page_size: 20 });
      }
      if (url.pathname === "/api/v1/admin/evals/runs" && method === "GET") {
        const isDatasetQuery = url.searchParams.get("dataset_id") === "eds_1";
        return jsonResponse({
          items: [
            {
              id: "erun_101",
              name: "Latest Run",
              dataset_id: "eds_1",
              dataset_version_id: "edv_1",
              baseline_run_id: null,
              baseline: false,
              execution_overrides: {},
              judge_config: {},
              trials_per_case: 1,
              budget_config: {},
              status: "completed",
              summary_metrics: { pass_rate: 1, passed_trials: 1, total_trials: 1 },
              trigger_source: "web",
              git_commit: null,
              triggered_by: TEST_ADMIN.id,
              started_at: "2026-12-10T00:00:00Z",
              finished_at: "2026-12-10T00:00:05Z",
              created_at: "2026-12-10T00:00:00Z",
              updated_at: "2026-12-10T00:00:05Z",
            },
          ],
          total: 101,
          page: 1,
          page_size: isDatasetQuery ? 100 : 20,
          recommended_baseline: isDatasetQuery
            ? {
                id: "erun_001",
                name: "历史推荐基线 v1",
                dataset_id: "eds_1",
                dataset_version_id: "edv_1",
                baseline_run_id: null,
                baseline: true,
                execution_overrides: {},
                judge_config: {},
                trials_per_case: 1,
                budget_config: {},
                status: "completed",
                summary_metrics: { pass_rate: 1, passed_trials: 1, total_trials: 1 },
                trigger_source: "web",
                git_commit: null,
                triggered_by: TEST_ADMIN.id,
                started_at: "2026-11-01T00:00:00Z",
                finished_at: "2026-11-01T00:00:05Z",
                created_at: "2026-11-01T00:00:00Z",
                updated_at: "2026-11-01T00:00:05Z",
              }
            : null,
        });
      }
      if (url.pathname === "/api/v1/admin/evals/runs/erun_101/trials" && method === "GET") {
        return jsonResponse({ items: [], total: 0, page: 1, page_size: 50 });
      }
      if (url.pathname === "/api/v1/admin/evals/runs/erun_101/diff" && method === "GET") {
        expect(url.searchParams.get("baseline")).toBe("erun_001");
        return jsonResponse({
          run_id: "erun_101",
          baseline_run_id: "erun_001",
          cases: [
            {
              case_id: "c1",
              change: "REGRESSED",
              baseline: metrics,
              current: { ...metrics, pass_rate: 0 },
            },
          ],
        });
      }
      return jsonResponse({}, 404);
    });
    vi.stubGlobal("fetch", fetchMock);

    renderApp(["/admin/evals"]);

    const user = userEvent.setup();
    await user.click(await screen.findByRole("tab", { name: "实验运行与报告" }));

    const select = await screen.findByRole("combobox", { name: "对比基线" });
    await waitFor(() => expect(select).toHaveTextContent("历史推荐基线 v1"));
    await user.click(select);
    expect(screen.getByRole("option", { name: "历史推荐基线 v1" })).toBeInTheDocument();
    await user.keyboard("{Escape}");
    expect(await screen.findByText("通过率下降")).toBeInTheDocument();
  });

  it("只在运行 Tab 请求评测记录，并通过分页切换运行页", async () => {
    const runCalls: URL[] = [];
    const run = (id: string, name: string) => ({
      id,
      name,
      dataset_id: "eds_1",
      dataset_version_id: "edv_1",
      baseline_run_id: null,
      baseline: false,
      execution_overrides: {},
      judge_config: {},
      trials_per_case: 1,
      budget_config: {},
      status: "failed",
      summary_metrics: {},
      trigger_source: "web",
      git_commit: null,
      triggered_by: TEST_ADMIN.id,
      started_at: "2026-12-10T00:00:00Z",
      finished_at: "2026-12-10T00:00:05Z",
      created_at: "2026-12-10T00:00:00Z",
      updated_at: "2026-12-10T00:00:05Z",
    });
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
              slug: "paged-eval",
              name: "分页评测集",
              description: "",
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
        runCalls.push(url);
        const page = Number(url.searchParams.get("page") ?? "1");
        return jsonResponse({
          items: [
            page === 1
              ? run("run_p1", "第一页实验")
              : run("run_p2", "第二页实验"),
          ],
          total: 45,
          page,
          page_size: 20,
        });
      }
      if (url.pathname.endsWith("/trials") && method === "GET") {
        return jsonResponse({ items: [], total: 0, page: 1, page_size: 50 });
      }
      return jsonResponse({}, 404);
    });
    vi.stubGlobal("fetch", fetchMock);

    renderApp(["/admin/evals"]);
    expect(await screen.findByText("分页评测集")).toBeInTheDocument();
    expect(runCalls).toHaveLength(0);

    const user = userEvent.setup();
    await user.click(screen.getByRole("tab", { name: "实验运行与报告" }));
    expect(await screen.findByText("第一页实验")).toBeInTheDocument();
    expect(runCalls[0]?.searchParams.get("page")).toBe("1");
    expect(runCalls[0]?.searchParams.get("page_size")).toBe("20");
    expect(screen.getByText("共 45 次")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "下一页" }));
    expect(await screen.findByText("第二页实验")).toBeInTheDocument();
    expect(runCalls[runCalls.length - 1]?.searchParams.get("page")).toBe("2");
  });

  it("新建评测集校验 Slug 规则并展示重名提示", async () => {
    const postBodies: Array<Record<string, unknown>> = [];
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
        return jsonResponse({ items: [], total: 0, page: 1, page_size: 20 });
      }
      if (url.pathname === "/api/v1/admin/evals/datasets" && method === "POST") {
        const body = JSON.parse(String(init?.body)) as Record<string, unknown>;
        postBodies.push(body);
        if (body.slug === "existing-eval") {
          return jsonResponse({ detail: "eval_dataset_slug_exists" }, 409);
        }
        return jsonResponse(
          {
            id: "eds_2",
            slug: body.slug,
            name: body.name,
            description: body.description ?? null,
            latest_version_no: 0,
            draft_dirty: false,
            tags: [],
            created_by: TEST_ADMIN.id,
            created_at: "2026-12-10T00:00:00Z",
            updated_at: "2026-12-10T00:00:00Z",
          },
          201,
        );
      }
      if (/^\/api\/v1\/admin\/evals\/datasets\/[^/]+\/cases$/.test(url.pathname)) {
        return jsonResponse({ items: [], total: 0 });
      }
      return jsonResponse({}, 404);
    });
    vi.stubGlobal("fetch", fetchMock);

    renderApp(["/admin/evals"]);
    const user = userEvent.setup();
    await user.click(await screen.findByRole("button", { name: "新建" }));
    const dialog = screen.getByRole("dialog", { name: "新建评测集" });
    const slugInput = within(dialog).getByPlaceholderText("例如: athena-agent-smoke");
    const nameInput = within(dialog).getByPlaceholderText("例如: Athena 核心回归集");

    await user.type(slugInput, "测试评测集");
    await user.type(nameInput, "回归评测集");
    await user.click(within(dialog).getByRole("button", { name: "创建" }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent(
      "Slug 需为 2-127 位小写字母、数字、下划线或连字符，且以字母或数字开头。",
    );
    expect(postBodies).toHaveLength(0);

    await user.clear(slugInput);
    await user.type(slugInput, "Existing-Eval");
    await user.click(within(dialog).getByRole("button", { name: "创建" }));
    expect(
      await within(dialog).findByText("该 Slug 已被其他评测集使用，请更换后重试。"),
    ).toBeInTheDocument();
    expect(postBodies).toEqual([{ slug: "existing-eval", name: "回归评测集" }]);

    await user.clear(slugInput);
    await user.type(slugInput, "New-Eval");
    await user.click(within(dialog).getByRole("button", { name: "创建" }));
    await waitFor(() => {
      expect(
        screen.queryByRole("dialog", { name: "新建评测集" }),
      ).not.toBeInTheDocument();
    });
    expect(postBodies[postBodies.length - 1]).toEqual({
      slug: "new-eval",
      name: "回归评测集",
    });
  });

  it("切换到 A/B 实验台 Tab 时仅渲染实验台内容，不显示实验运行记录", async () => {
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
        return jsonResponse({ items: [], total: 0, page: 1, page_size: 20 });
      }
      if (url.pathname === "/api/v1/admin/evals/experiments" && method === "GET") {
        return jsonResponse({ items: [], total: 0, page: 1, page_size: 20 });
      }
      return jsonResponse({}, 404);
    });
    vi.stubGlobal("fetch", fetchMock);

    renderApp(["/admin/evals"]);
    const user = userEvent.setup();
    await user.click(await screen.findByRole("tab", { name: "A/B 实验台" }));

    expect(
      await screen.findByRole("heading", { level: 2, name: "多版本 A/B 实验台" }),
    ).toBeInTheDocument();
    expect(screen.getByText("暂无 A/B 实验")).toBeInTheDocument();
    expect(screen.queryByRole("heading", { level: 2, name: "实验运行记录" })).not.toBeInTheDocument();
  });
});
