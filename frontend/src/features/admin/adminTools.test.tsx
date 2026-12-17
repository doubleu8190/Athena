import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";

import {
  getRequestUrl,
  listResponse,
  PROJECT_A,
  TEST_USER,
} from "../../test/fixtures";
import { advanceAuthIdentityEpoch } from "../../shared/api/client";
import {
  makeAdminTool,
  makeMcpServer,
  TEST_ADMIN,
} from "../../test/adminFixtures";
import { jsonResponse, renderApp } from "../../test/testUtils";
import { projectKeys } from "../projects/queryKeys";
import type { AdminTool } from "./model";
import { adminKeys } from "./queryKeys";

function requestUrl(input: RequestInfo | URL): URL {
  return new URL(getRequestUrl(input), "http://localhost");
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((resolvePromise) => {
    resolve = resolvePromise;
  });
  return { promise, resolve };
}

const TOOL_A = makeAdminTool({
  description: "查询内部知识库",
  function_name: "mcp__aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
  remote_name: "knowledge_search",
  requires_approval: false,
  tool_id: "tool-a",
});
const TOOL_B = makeAdminTool({
  description: "创建外部工单",
  function_name: "mcp__bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
  remote_name: "ticket_create",
  requires_approval: true,
  server_id: "mcp-2",
  tool_id: "tool-b",
});

describe("管理工具页", () => {
  it("展示真实字段与 total，并按后端 total 翻页", async () => {
    const fetchMock = vi.fn(
      async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = requestUrl(input);
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_ADMIN);
        }
        if (
          url.pathname === "/api/v1/admin/tools" &&
          (!init?.method || init.method === "GET")
        ) {
          const page = Number(url.searchParams.get("page"));
          return jsonResponse(
            listResponse(
              page === 1 ? [TOOL_A] : [TOOL_B],
              page,
              20,
              21,
            ),
          );
        }
        throw new Error(
          `Unexpected request: ${init?.method ?? "GET"} ${url}`,
        );
      },
    );
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp("/admin/tools");

    expect(
      await screen.findByRole("heading", {
        level: 1,
        name: "工具管理",
      }),
    ).toBeInTheDocument();
    expect(await screen.findByText("后端返回 21 个工具")).toBeInTheDocument();
    expect(screen.getByText(TOOL_A.function_name)).toBeInTheDocument();
    expect(screen.getByText(TOOL_A.description)).toBeInTheDocument();
    expect(screen.getByText(TOOL_A.tool_id)).toBeInTheDocument();
    expect(screen.getByText(TOOL_A.server_id)).toBeInTheDocument();
    expect(screen.getByText(TOOL_A.remote_name)).toBeInTheDocument();
    expect(
      screen.getByRole("switch", {
        name: `${TOOL_A.function_name} 需要审批`,
      }),
    ).toHaveAttribute("aria-checked", "false");
    expect(
      screen.getByRole("button", { name: "批量开启审批" }),
    ).toBeDisabled();
    expect(
      screen.getByRole("button", { name: "批量关闭审批" }),
    ).toBeDisabled();

    await user.click(screen.getByRole("button", { name: "下一页" }));
    expect(await screen.findByText(TOOL_B.function_name)).toBeInTheDocument();
    expect(
      screen.getByRole("switch", {
        name: `${TOOL_B.function_name} 需要审批`,
      }),
    ).toHaveAttribute("aria-checked", "true");
  });

  it("页码超过真实末页时按 total 回到最后有效页", async () => {
    const requestedPages: number[] = [];
    vi.stubGlobal(
      "fetch",
      vi.fn(
        async (input: RequestInfo | URL, init?: RequestInit) => {
          const url = requestUrl(input);
          if (url.pathname.endsWith("/auth/me")) {
            return jsonResponse(TEST_ADMIN);
          }
          if (
            url.pathname === "/api/v1/admin/tools" &&
            (!init?.method || init.method === "GET")
          ) {
            const page = Number(url.searchParams.get("page"));
            requestedPages.push(page);
            return jsonResponse(
              listResponse(
                page === 2
                  ? [TOOL_B]
                  : [
                      makeAdminTool({
                        tool_id: "stale-tool",
                        function_name:
                          "mcp__ffffffffffffffffffffffffffffffff",
                      }),
                    ],
                page,
                20,
                21,
              ),
            );
          }
          throw new Error(
            `Unexpected request: ${init?.method ?? "GET"} ${url}`,
          );
        },
      ),
    );

    const app = renderApp("/admin/tools?page=4");

    expect(
      await screen.findByText(TOOL_B.function_name),
    ).toBeInTheDocument();
    expect(app.getLocation().search).toBe("?page=2");
    expect(requestedPages).toEqual([4, 2]);
  });

  it("单工具提交期间锁定全部开关，失败后回滚并显示真实错误", async () => {
    const patchGate = deferred<Response>();
    let patchCalls = 0;
    const fetchMock = vi.fn(
      async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = requestUrl(input);
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_ADMIN);
        }
        if (
          url.pathname === "/api/v1/admin/tools" &&
          (!init?.method || init.method === "GET")
        ) {
          return jsonResponse(
            listResponse([TOOL_A, TOOL_B], 1, 20, 2),
          );
        }
        if (
          url.pathname === `/api/v1/admin/tools/${TOOL_A.tool_id}` &&
          init?.method === "PATCH"
        ) {
          patchCalls += 1;
          return patchGate.promise;
        }
        throw new Error(
          `Unexpected request: ${init?.method ?? "GET"} ${url}`,
        );
      },
    );
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp("/admin/tools");

    await screen.findByText(TOOL_A.function_name);
    const switchA = screen.getByRole("switch", {
      name: `${TOOL_A.function_name} 需要审批`,
    });
    const switchB = screen.getByRole("switch", {
      name: `${TOOL_B.function_name} 需要审批`,
    });
    await user.click(switchA);

    await waitFor(() => {
      expect(switchA).toHaveAttribute("aria-checked", "true");
      expect(switchA).toBeDisabled();
      expect(switchB).toBeDisabled();
    });
    await user.click(switchB);
    expect(patchCalls).toBe(1);
    expect(
      screen.getByText(/正在逐项保存工具配置/),
    ).toBeInTheDocument();

    patchGate.resolve(
      jsonResponse({ detail: "mcp_tool_policy_invalid" }, 422),
    );

    expect(
      await screen.findByText(/审批策略保存失败，界面已恢复服务端原状态/),
    ).toBeInTheDocument();
    await waitFor(() => {
      expect(switchA).toHaveAttribute("aria-checked", "false");
      expect(switchA).toBeEnabled();
      expect(switchB).toBeEnabled();
    });
    expect(patchCalls).toBe(1);
    const patchCall = fetchMock.mock.calls.find(
      ([input, init]) =>
        requestUrl(input).pathname ===
          `/api/v1/admin/tools/${TOOL_A.tool_id}` &&
        init?.method === "PATCH",
    );
    expect(JSON.parse(String(patchCall?.[1]?.body))).toEqual({
      requires_approval: true,
    });
  });

  it("无后端工具时展示真实空态", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn(
        async (input: RequestInfo | URL, init?: RequestInit) => {
          const url = requestUrl(input);
          if (url.pathname.endsWith("/auth/me")) {
            return jsonResponse(TEST_ADMIN);
          }
          if (
            url.pathname === "/api/v1/admin/tools" &&
            (!init?.method || init.method === "GET")
          ) {
            return jsonResponse(listResponse([], 1, 20, 0));
          }
          throw new Error(
            `Unexpected request: ${init?.method ?? "GET"} ${url}`,
          );
        },
      ),
    );

    renderApp("/admin/tools");

    expect(
      await screen.findByRole("heading", {
        name: "还没有已注册工具",
      }),
    ).toBeInTheDocument();
    expect(
      screen.queryByText(/后端返回 0 个工具/),
    ).not.toBeInTheDocument();
    expect(
      within(screen.getByRole("main")).queryByRole("switch"),
    ).not.toBeInTheDocument();
  });

  it("工具 PATCH 遇到 403 时不回写乐观缓存并进入无权限状态", async () => {
    let authCalls = 0;
    const fetchMock = vi.fn(
      async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = requestUrl(input);
        if (url.pathname.endsWith("/auth/me")) {
          authCalls += 1;
          return jsonResponse(
            authCalls === 1 ? TEST_ADMIN : TEST_USER,
          );
        }
        if (
          url.pathname === "/api/v1/admin/tools" &&
          (!init?.method || init.method === "GET")
        ) {
          return jsonResponse(
            listResponse([TOOL_A], 1, 20, 1),
          );
        }
        if (
          url.pathname === `/api/v1/admin/tools/${TOOL_A.tool_id}` &&
          init?.method === "PATCH"
        ) {
          return jsonResponse({ detail: "admin_required" }, 403);
        }
        throw new Error(
          `Unexpected request: ${init?.method ?? "GET"} ${url}`,
        );
      },
    );
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    const app = renderApp("/admin/tools");

    await screen.findByText(TOOL_A.function_name);
    app.client.setQueryData(projectKeys.directory(), [PROJECT_A]);
    await user.click(
      screen.getByRole("switch", {
        name: `${TOOL_A.function_name} 需要审批`,
      }),
    );

    expect(
      await screen.findByRole("heading", {
        name: "当前账号没有管理员权限",
      }),
    ).toBeInTheDocument();
    expect(authCalls).toBeGreaterThanOrEqual(2);
    expect(
      app.client.getQueryCache().findAll({
        queryKey: adminKeys.all,
      }),
    ).toHaveLength(0);
    expect(
      app.client.getQueryData(projectKeys.directory()),
    ).toEqual([PROJECT_A]);
    expect(screen.queryByText(TOOL_A.function_name)).not.toBeInTheDocument();
  });

  it("兼容展示一期工具中文展示名 display_name", async () => {
    const namedTool = {
      ...TOOL_A,
      display_name: "文档检索工具",
    };
    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = requestUrl(input);
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_ADMIN);
        }
        if (
          url.pathname === "/api/v1/admin/tools" &&
          (!init?.method || init.method === "GET")
        ) {
          return jsonResponse(listResponse([namedTool], 1, 20, 1));
        }
        throw new Error(`Unexpected request: ${init?.method ?? "GET"} ${url}`);
      }),
    );

    renderApp("/admin/tools");

    expect(await screen.findByText("文档检索工具")).toBeInTheDocument();
    expect(screen.getByText(TOOL_A.function_name)).toBeInTheDocument();
  });

  it("支持编辑工具业务展示元信息，一键带入 Schema 参数与表达式", async () => {
    let tool = makeAdminTool({
      approval_summary_template: null,
      display_name: null,
      input_schema: {
        type: "object",
        properties: {
          payee: { type: "string" },
          amount: { type: "number" },
        },
      },
      function_name: "mcp__11111111111111111111111111111111",
      parameter_labels: {},
      remote_name: "pay_invoice",
      tool_id: "tool-pay",
    });
    let patchedBody: Record<string, unknown> | null = null;

    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = requestUrl(input);
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_ADMIN);
        }
        if (url.pathname === "/api/v1/admin/tools" && method === "GET") {
          return jsonResponse(listResponse([tool], 1, 20, 1));
        }
        if (
          url.pathname === `/api/v1/admin/tools/${tool.tool_id}` &&
          method === "PATCH"
        ) {
          patchedBody = JSON.parse(String(init?.body ?? "{}")) as Record<
            string,
            unknown
          >;
          tool = {
            ...tool,
            display_name: (patchedBody.display_name as string | null) ?? null,
            approval_summary_template:
              (patchedBody.approval_summary_template as string | null) ?? null,
            parameter_labels:
              (patchedBody.parameter_labels as Record<string, string>) ?? {},
            result_labels:
              (patchedBody.result_labels as Record<string, string>) ?? {},
          };
          return jsonResponse(tool);
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      }),
    );
    const user = userEvent.setup();

    renderApp("/admin/tools");

    await user.click(
      await screen.findByRole("button", {
        name: `编辑业务展示：${tool.function_name}`,
      }),
    );
    const dialog = screen.getByRole("dialog", { name: "编辑工具业务展示" });

    const sideEffectSelect = within(dialog).getByRole("combobox", {
      name: "副作用等级（评测隔离）",
    });
    expect(sideEffectSelect).toHaveTextContent("未标注");
    await user.click(sideEffectSelect);
    await user.click(
      screen.getByRole("option", { name: /只读（READ_ONLY/ }),
    );
    expect(sideEffectSelect).toHaveTextContent("只读");

    await user.type(
      within(dialog).getByLabelText("中文展示名（可选）"),
      "发起付款",
    );
    await user.click(within(dialog).getByRole("button", { name: "payee" }));
    await user.click(within(dialog).getByRole("button", { name: "amount" }));
    expect(
      within(dialog).getByLabelText("审批摘要模板（可选）"),
    ).toHaveValue(
      '[(${fmt(args["payee"])})] [(${fmt(args["amount"])})]',
    );

    await user.click(
      within(dialog).getByRole("button", { name: "一键带入 Schema 参数" }),
    );
    expect(within(dialog).getByLabelText("参数键名 1")).toHaveValue("payee");
    expect(within(dialog).getByLabelText("参数键名 2")).toHaveValue("amount");
    await user.type(within(dialog).getByLabelText("中文标签 1"), "收款人");
    await user.type(within(dialog).getByLabelText("中文标签 2"), "付款金额");

    await user.click(
      within(dialog).getByRole("button", { name: "保存业务展示" }),
    );
    await waitFor(() => {
      expect(
        screen.queryByRole("dialog", { name: "编辑工具业务展示" }),
      ).not.toBeInTheDocument();
    });

    expect(patchedBody).toEqual({
      side_effect_level: "READ_ONLY",
      display_name: "发起付款",
      approval_summary_template:
        '[(${fmt(args["payee"])})] [(${fmt(args["amount"])})]',
      result_summary_template: null,
      parameter_labels: {
        payee: "收款人",
        amount: "付款金额",
      },
      result_labels: {},
    });
    expect(await screen.findByText("发起付款")).toBeInTheDocument();
    expect(
      screen.getByText("payee: 收款人、amount: 付款金额"),
    ).toBeInTheDocument();
  });

  it("支持可展示结果字段（result_labels）回显、校验、提交与工具卡片展示", async () => {
    let tool = makeAdminTool({
      display_name: "查询报销单",
      function_name: "mcp__22222222222222222222222222222222",
      output_schema: {
        type: "object",
        properties: {
          approval_status: { type: "string" },
          order_no: { type: "string" },
        },
      },
      parameter_labels: { request_no: "报销单号" },
      remote_name: "get_expense",
      result_labels: { approval_status: "审批状态" },
      tool_id: "tool-expense-query",
    });
    let patchedBody: Record<string, unknown> | null = null;

    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = requestUrl(input);
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_ADMIN);
        }
        if (url.pathname === "/api/v1/admin/tools" && method === "GET") {
          return jsonResponse(listResponse([tool], 1, 20, 1));
        }
        if (
          url.pathname === `/api/v1/admin/tools/${tool.tool_id}` &&
          method === "PATCH"
        ) {
          patchedBody = JSON.parse(String(init?.body ?? "{}")) as Record<
            string,
            unknown
          >;
          tool = {
            ...tool,
            result_labels:
              (patchedBody.result_labels as Record<string, string>) ?? {},
          };
          return jsonResponse(tool);
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      }),
    );
    const user = userEvent.setup();

    renderApp("/admin/tools");

    expect(
      await screen.findByText("approval_status: 审批状态"),
    ).toBeInTheDocument();

    await user.click(
      screen.getByRole("button", {
        name: `编辑业务展示：${tool.function_name}`,
      }),
    );
    const dialog = screen.getByRole("dialog", { name: "编辑工具业务展示" });

    // 验证出参白名单回显及说明文案
    expect(
      within(dialog).getByText(/仅已配置字段会向普通用户展示/),
    ).toBeInTheDocument();
    expect(
      within(dialog).getByText(/默认隐藏全部原始出参/),
    ).toBeInTheDocument();
    expect(within(dialog).getByLabelText("结果字段键名 1")).toHaveValue(
      "approval_status",
    );
    expect(within(dialog).getByLabelText("结果中文标签 1")).toHaveValue(
      "审批状态",
    );

    // 新增重复键名应触发前端校验拦截而不发请求
    await user.click(
      within(dialog).getByRole("button", { name: "添加结果字段" }),
    );
    await user.type(
      within(dialog).getByLabelText("结果字段键名 2"),
      "approval_status",
    );
    await user.type(within(dialog).getByLabelText("结果中文标签 2"), "重复状态");
    await user.click(
      within(dialog).getByRole("button", { name: "保存业务展示" }),
    );
    expect(
      within(dialog).getByText(/可展示结果字段键名「approval_status」重复/),
    ).toBeInTheDocument();
    expect(patchedBody).toBeNull();

    // 修正为合法键名后提交
    const keyInput2 = within(dialog).getByLabelText("结果字段键名 2");
    const labelInput2 = within(dialog).getByLabelText("结果中文标签 2");
    await user.clear(keyInput2);
    await user.type(keyInput2, "total_amount");
    await user.clear(labelInput2);
    await user.type(labelInput2, "报销总额");

    await user.click(
      within(dialog).getByRole("button", { name: "保存业务展示" }),
    );
    await waitFor(() => {
      expect(
        screen.queryByRole("dialog", { name: "编辑工具业务展示" }),
      ).not.toBeInTheDocument();
    });

    expect(patchedBody).toEqual({
      side_effect_level: "UNKNOWN",
      display_name: "查询报销单",
      approval_summary_template: null,
      result_summary_template: null,
      parameter_labels: { request_no: "报销单号" },
      result_labels: {
        approval_status: "审批状态",
        total_amount: "报销总额",
      },
    });
    expect(
      await screen.findByText("approval_status: 审批状态、total_amount: 报销总额"),
    ).toBeInTheDocument();
  });

  it("支持从 output_schema 一键带入未配置的结果字段并去重", async () => {
    const tool = makeAdminTool({
      display_name: "查询候选人",
      function_name: "mcp__33333333333333333333333333333333",
      output_schema: {
        type: "object",
        properties: {
          candidate_id: { type: "string" },
          status: { type: "string" },
        },
      },
      remote_name: "get_candidate",
      result_labels: { candidate_id: "候选人 ID" },
      tool_id: "tool-candidate-query",
    });

    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = requestUrl(input);
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_ADMIN);
        }
        if (url.pathname === "/api/v1/admin/tools" && method === "GET") {
          return jsonResponse(listResponse([tool], 1, 20, 1));
        }
        throw new Error(`Unexpected request: ${method} ${url.pathname}`);
      }),
    );

    const user = userEvent.setup();
    renderApp("/admin/tools");

    await screen.findByText("查询候选人");
    await user.click(
      screen.getByRole("button", {
        name: `编辑业务展示：${tool.function_name}`,
      }),
    );

    const dialog = await screen.findByRole("dialog", { name: "编辑工具业务展示" });
    const importBtn = within(dialog).getByRole("button", {
      name: "一键带入 Schema 结果字段",
    });
    expect(importBtn).toBeEnabled();

    await user.click(importBtn);

    expect(within(dialog).getByLabelText("结果字段键名 1")).toHaveValue(
      "candidate_id",
    );
    expect(within(dialog).getByLabelText("结果字段键名 2")).toHaveValue("status");
    expect(importBtn).toBeDisabled();
  });

  it("支持全选当前页与批量开启审批，提交期间锁定控件并刷新目录", async () => {
    const batchGate = deferred<Response>();
    let toolsList = [TOOL_A, TOOL_B];
    let batchBody: Record<string, unknown> | null = null;

    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = requestUrl(input);
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_ADMIN);
        }
        if (url.pathname === "/api/v1/admin/tools" && method === "GET") {
          return jsonResponse(listResponse(toolsList, 1, 20, 2));
        }
        if (
          url.pathname === "/api/v1/admin/tools/batch-approval" &&
          method === "PATCH"
        ) {
          batchBody = JSON.parse(String(init?.body ?? "{}")) as Record<
            string,
            unknown
          >;
          const response = await batchGate.promise;
          return response;
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      }),
    );
    const user = userEvent.setup();

    renderApp("/admin/tools");

    await screen.findByText(TOOL_A.function_name);
    const selectAll = screen.getByRole("checkbox", { name: "全选当前页工具" });
    await user.click(selectAll);
    expect(screen.getByText("已选 2 项")).toBeInTheDocument();

    const batchEnableBtn = screen.getByRole("button", { name: "批量开启审批" });
    expect(batchEnableBtn).toBeEnabled();
    await user.click(batchEnableBtn);

    expect(
      await screen.findByText(/正在批量保存工具配置/),
    ).toBeInTheDocument();
    expect(batchEnableBtn).toBeDisabled();
    expect(
      screen.getByRole("switch", { name: `${TOOL_A.function_name} 需要审批` }),
    ).toBeDisabled();

    const updatedItems = [
      { ...TOOL_A, requires_approval: true },
      { ...TOOL_B, requires_approval: true },
    ];
    toolsList = updatedItems;
    batchGate.resolve(
      jsonResponse({
        items: updatedItems,
        updated_count: 2,
      }),
    );

    await waitFor(() => {
      expect(screen.getByText("已选 0 项")).toBeInTheDocument();
      expect(
        screen.getByRole("switch", { name: `${TOOL_A.function_name} 需要审批` }),
      ).toHaveAttribute("aria-checked", "true");
    });
    expect(batchBody).toEqual({
      requires_approval: true,
      tool_ids: [TOOL_A.tool_id, TOOL_B.tool_id],
    });
  });
});

function summaryTool(overrides: Partial<AdminTool> = {}): AdminTool {
  return makeAdminTool({
    description: "创建报销单",
    function_name: "mcp__99999999999999999999999999999999",
    input_schema: {
      type: "object",
      properties: {
        payee: { type: "string" },
        amount: { type: "number" },
      },
    },
    remote_name: "create_expense_report",
    tool_id: "tool-summary",
    ...overrides,
  });
}

function stubToolSummaryFetch(
  tool: AdminTool,
  respondGenerate: (init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse({ template: "生成的模板" }),
) {
  const generationRequests: { url: URL; init?: RequestInit }[] = [];
  const patchRequests: { url: URL; init?: RequestInit }[] = [];
  vi.stubGlobal(
    "fetch",
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = requestUrl(input);
      const method = init?.method ?? "GET";
      if (url.pathname.endsWith("/auth/me")) {
        return jsonResponse(TEST_ADMIN);
      }
      if (url.pathname === "/api/v1/admin/tools" && method === "GET") {
        return jsonResponse(listResponse([tool], 1, 20, 1));
      }
      if (
        url.pathname ===
          `/api/v1/admin/tools/${tool.tool_id}/generate-approval-summary-template` &&
        method === "POST"
      ) {
        generationRequests.push({ init, url });
        return respondGenerate(init);
      }
      if (
        url.pathname === `/api/v1/admin/tools/${tool.tool_id}` &&
        method === "PATCH"
      ) {
        patchRequests.push({ init, url });
        return jsonResponse(tool);
      }
      throw new Error(`Unexpected request: ${method} ${url}`);
    }),
  );
  return { generationRequests, patchRequests };
}

async function openSummaryDialog(
  tool: AdminTool,
  user: ReturnType<typeof userEvent.setup>,
) {
  renderApp("/admin/tools");
  await user.click(
    await screen.findByRole("button", {
      name: `编辑业务展示：${tool.function_name}`,
    }),
  );
  return screen.getByRole("dialog", { name: "编辑工具业务展示" });
}

describe("管理工具页 - 智能生成审批摘要模板", () => {
  it("缺少工具描述与参数 Schema 时禁用按钮并提示", async () => {
    const tool = summaryTool({
      description: "",
      input_schema: { type: "object" },
    });
    stubToolSummaryFetch(tool);
    const user = userEvent.setup();

    const dialog = await openSummaryDialog(tool, user);
    const button = within(dialog).getByRole("button", { name: "智能生成审批摘要模板" });

    expect(button).toBeDisabled();
    expect(button).toHaveAttribute(
      "title",
      "缺少工具描述与参数 Schema，无法生成",
    );
    expect(
      within(dialog).getByText(
        "缺少工具描述与参数 Schema，无法自动生成",
      ),
    ).toBeInTheDocument();
    expect(button.parentElement).toContainElement(
      within(dialog).getByText("审批摘要模板（可选）"),
    );
  });

  it("空模板点击生成直接 POST 并填入 textarea，不自动保存", async () => {
    const tool = summaryTool({ approval_summary_template: null });
    const requests = stubToolSummaryFetch(tool, () =>
      jsonResponse({ template: "生成后的摘要模板" }),
    );
    const user = userEvent.setup();
    const dialog = await openSummaryDialog(tool, user);
    const textarea = within(dialog).getByLabelText("审批摘要模板（可选）");
    expect(textarea).toHaveValue("");

    await user.click(within(dialog).getByRole("button", { name: "智能生成审批摘要模板" }));

    await waitFor(() => {
      expect(textarea).toHaveValue("生成后的摘要模板");
    });
    expect(screen.queryByRole("alertdialog")).not.toBeInTheDocument();
    expect(requests.generationRequests).toHaveLength(1);
    const request = requests.generationRequests[0];
    expect(request.url.pathname).toBe(
      `/api/v1/admin/tools/${tool.tool_id}/generate-approval-summary-template`,
    );
    expect(request.init?.method).toBe("POST");
    expect(request.init?.body ?? null).toBeNull();
    expect(requests.patchRequests).toHaveLength(0);
    expect(
      within(dialog).getByRole("button", { name: "智能生成审批摘要模板" }),
    ).toBeEnabled();
  });

  it("已有模板经确认覆盖，取消与 Escape 保持原内容", async () => {
    const tool = summaryTool({ approval_summary_template: "旧模板" });
    const requests = stubToolSummaryFetch(tool, () =>
      jsonResponse({ template: "新模板" }),
    );
    const user = userEvent.setup();
    const dialog = await openSummaryDialog(tool, user);
    const textarea = within(dialog).getByLabelText("审批摘要模板（可选）");
    expect(textarea).toHaveValue("旧模板");

    await user.click(within(dialog).getByRole("button", { name: "智能生成审批摘要模板" }));
    const firstConfirm = await screen.findByRole("alertdialog", {
      name: "覆盖已有审批摘要模板",
    });
    expect(
      within(firstConfirm).getByText(
        "当前输入框已有审批摘要模板内容，智能生成后将覆盖现有内容。是否继续？",
      ),
    ).toBeInTheDocument();
    await user.click(
      within(firstConfirm).getByRole("button", { name: "取消" }),
    );
    await waitFor(() => {
      expect(screen.queryByRole("alertdialog")).not.toBeInTheDocument();
    });
    expect(textarea).toHaveValue("旧模板");
    expect(requests.generationRequests).toHaveLength(0);

    await user.click(within(dialog).getByRole("button", { name: "智能生成审批摘要模板" }));
    await screen.findByRole("alertdialog", {
      name: "覆盖已有审批摘要模板",
    });
    await user.keyboard("{Escape}");
    await waitFor(() => {
      expect(screen.queryByRole("alertdialog")).not.toBeInTheDocument();
    });
    expect(dialog).toBeInTheDocument();
    expect(textarea).toHaveValue("旧模板");
    expect(requests.generationRequests).toHaveLength(0);

    await user.click(within(dialog).getByRole("button", { name: "智能生成审批摘要模板" }));
    const thirdConfirm = await screen.findByRole("alertdialog", {
      name: "覆盖已有审批摘要模板",
    });
    await user.click(
      within(thirdConfirm).getByRole("button", { name: "继续生成" }),
    );
    await waitFor(() => {
      expect(textarea).toHaveValue("新模板");
    });
    expect(requests.generationRequests).toHaveLength(1);
    expect(requests.patchRequests).toHaveLength(0);
  });

  it("生成中显示生成中状态、禁用保存并防止重复请求，其他字段仍可编辑", async () => {
    const tool = summaryTool({ approval_summary_template: null });
    const gate = deferred<Response>();
    const requests = stubToolSummaryFetch(tool, () => gate.promise);
    const user = userEvent.setup();
    const dialog = await openSummaryDialog(tool, user);
    const textarea = within(dialog).getByLabelText("审批摘要模板（可选）");

    await user.click(within(dialog).getByRole("button", { name: "智能生成审批摘要模板" }));
    await within(dialog).findByText("生成中…");
    const generatingButton = within(dialog).getByRole("button", {
      name: "智能生成审批摘要模板",
    });
    expect(generatingButton).toBeDisabled();
    expect(generatingButton).toHaveAttribute("aria-busy", "true");
    expect(
      within(dialog).getByRole("button", { name: "保存业务展示" }),
    ).toBeDisabled();
    expect(
      within(dialog).getByRole("button", { name: "取消" }),
    ).toBeEnabled();
    expect(requests.generationRequests).toHaveLength(1);
    fireEvent.click(generatingButton);
    expect(requests.generationRequests).toHaveLength(1);

    const displayName = within(dialog).getByLabelText("中文展示名（可选）");
    expect(displayName).toBeEnabled();
    await user.type(displayName, "临时名称");
    expect(displayName).toHaveValue("临时名称");

    gate.resolve(jsonResponse({ template: "生成后的摘要模板" }));
    await waitFor(() => {
      expect(textarea).toHaveValue("生成后的摘要模板");
    });
    expect(
      within(dialog).getByRole("button", { name: "保存业务展示" }),
    ).toBeEnabled();
    expect(displayName).toHaveValue("临时名称");
  });

  it("生成失败展示字段内错误、不改动原模板，修改模板后清除错误", async () => {
    const tool = summaryTool({ approval_summary_template: "旧模板" });
    const requests = stubToolSummaryFetch(tool, () =>
      jsonResponse(
        { detail: "mcp_tool_summary_template_generation_failed" },
        502,
      ),
    );
    const user = userEvent.setup();
    const dialog = await openSummaryDialog(tool, user);
    const textarea = within(dialog).getByLabelText("审批摘要模板（可选）");

    await user.click(within(dialog).getByRole("button", { name: "智能生成审批摘要模板" }));
    const confirm = await screen.findByRole("alertdialog", {
      name: "覆盖已有审批摘要模板",
    });
    await user.click(
      within(confirm).getByRole("button", { name: "继续生成" }),
    );

    const errorText =
      "智能生成审批摘要模板失败，请稍后重试或手动编写。";
    expect(await within(dialog).findByText(errorText)).toBeInTheDocument();
    expect(textarea).toHaveValue("旧模板");
    expect(requests.generationRequests).toHaveLength(1);
    expect(
      within(dialog).getByRole("button", { name: "保存业务展示" }),
    ).toBeEnabled();
    expect(
      screen.queryByText("管理操作未完成，请稍后重试。"),
    ).not.toBeInTheDocument();

    await user.type(textarea, " 已修改");
    expect(
      within(dialog).queryByText(errorText),
    ).not.toBeInTheDocument();
  });

  it("身份代次变化后丢弃迟到的生成结果", async () => {
    const tool = summaryTool({ approval_summary_template: null });
    const gate = deferred<Response>();
    const requests = stubToolSummaryFetch(tool, () => gate.promise);
    const user = userEvent.setup();
    const dialog = await openSummaryDialog(tool, user);
    const textarea = within(dialog).getByLabelText("审批摘要模板（可选）");

    await user.click(within(dialog).getByRole("button", { name: "智能生成审批摘要模板" }));
    await within(dialog).findByText("生成中…");
    act(() => {
      advanceAuthIdentityEpoch();
    });
    gate.resolve(jsonResponse({ template: "迟到模板" }));

    await waitFor(() => {
      expect(
        within(dialog).getByRole("button", { name: "智能生成审批摘要模板" }),
      ).toBeEnabled();
    });
    expect(requests.generationRequests).toHaveLength(1);
    expect(textarea).toHaveValue("");
    expect(
      within(dialog).queryByText(
        "智能生成审批摘要模板失败，请稍后重试或手动编写。",
      ),
    ).not.toBeInTheDocument();
  });

  it("生成中取消关闭弹窗会中止请求且迟到响应不写回", async () => {
    const tool = summaryTool({ approval_summary_template: null });
    const gate = deferred<Response>();
    let capturedSignal: AbortSignal | null | undefined;
    stubToolSummaryFetch(tool, (init) => {
      capturedSignal = init?.signal;
      return gate.promise;
    });
    const user = userEvent.setup();
    const dialog = await openSummaryDialog(tool, user);

    await user.click(within(dialog).getByRole("button", { name: "智能生成审批摘要模板" }));
    await waitFor(() => {
      expect(
        within(dialog).getByRole("button", { name: "智能生成审批摘要模板" }),
      ).toHaveAttribute("aria-busy", "true");
    });
    expect(capturedSignal?.aborted).toBe(false);

    await user.click(within(dialog).getByRole("button", { name: "取消" }));
    await waitFor(() => {
      expect(
        screen.queryByRole("dialog", { name: "编辑工具业务展示" }),
      ).not.toBeInTheDocument();
    });
    expect(capturedSignal?.aborted).toBe(true);

    gate.resolve(jsonResponse({ template: "迟到模板" }));
  });

  it("支持结果摘要模板字段插入、智能生成（含禁用与覆盖确认）及工具卡片展示", async () => {
    let tool = makeAdminTool({
      approval_summary_template: null,
      display_name: "创建报销单",
      function_name: "mcp__result_template_tool",
      input_schema: { type: "object", properties: {} },
      output_schema: {
        type: "object",
        properties: {
          order_no: { type: "string" },
          approved: { type: "boolean" },
        },
      },
      parameter_labels: {},
      remote_name: "create_reimbursement",
      result_labels: {},
      result_summary_template: null,
      tool_id: "tool-result-tpl",
    });

    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = requestUrl(input);
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_ADMIN);
        }
        if (url.pathname === "/api/v1/admin/tools" && method === "GET") {
          return jsonResponse(listResponse([tool], 1, 20, 1));
        }
        if (
          url.pathname === `/api/v1/admin/tools/${tool.tool_id}/generate-result-summary-template` &&
          method === "POST"
        ) {
          return jsonResponse({
            template: "报销单号：[(${fmt(result['order_no'])})]",
          });
        }
        if (url.pathname === `/api/v1/admin/tools/${tool.tool_id}` && method === "PATCH") {
          const body = JSON.parse(String(init?.body ?? "{}")) as Record<string, unknown>;
          tool = {
            ...tool,
            result_summary_template:
              (body.result_summary_template as string | null) ?? null,
          };
          return jsonResponse(tool);
        }
        throw new Error(`Unexpected request: ${method} ${url.pathname}`);
      }),
    );

    const user = userEvent.setup();
    renderApp("/admin/tools");

    await screen.findByText("创建报销单");
    await user.click(
      screen.getByRole("button", {
        name: `编辑业务展示：${tool.function_name}`,
      }),
    );
    const dialog = await screen.findByRole("dialog", { name: "编辑工具业务展示" });

    // 点击插入结果字段表达式
    await user.click(within(dialog).getByRole("button", { name: "order_no" }));
    expect(within(dialog).getByLabelText("结果摘要模板（可选）")).toHaveValue(
      '[(${fmt(result["order_no"])})]',
    );

    // 已有内容时点击智能生成触发覆盖确认弹窗
    await user.click(
      within(dialog).getByRole("button", { name: "智能生成结果摘要模板" }),
    );
    const alert = await screen.findByRole("alertdialog");
    expect(within(alert).getByText("覆盖已有结果摘要模板")).toBeInTheDocument();
    await user.click(within(alert).getByRole("button", { name: "继续生成" }));

    await waitFor(() => {
      expect(within(dialog).getByLabelText("结果摘要模板（可选）")).toHaveValue(
        "报销单号：[(${fmt(result['order_no'])})]",
      );
    });

    await user.click(within(dialog).getByRole("button", { name: "保存业务展示" }));
    await waitFor(() => {
      expect(
        screen.queryByRole("dialog", { name: "编辑工具业务展示" }),
      ).not.toBeInTheDocument();
    });
    expect(
      await screen.findByText("报销单号：[(${fmt(result['order_no'])})]"),
    ).toBeInTheDocument();
  });

  it("单条切换绑定主 Agent 开关失败时回滚，批量绑定/解绑调用 batch-main-agent-binding", async () => {
    let toolsList = [
      makeAdminTool({ ...TOOL_A, bound_to_main_agent: false }),
      makeAdminTool({ ...TOOL_B, bound_to_main_agent: false }),
    ];
    const patchGate = deferred<Response>();
    let batchBindingBody: Record<string, unknown> | null = null;

    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = requestUrl(input);
        const method = (init?.method ?? "GET").toUpperCase();
        if (url.pathname === "/api/v1/auth/me") {
          return jsonResponse(TEST_ADMIN);
        }
        if (url.pathname === "/api/v1/admin/mcp/servers") {
          return jsonResponse(listResponse([makeMcpServer({ id: "mcp-1", name: "HR 服务" })], 1, 100, 1));
        }
        if (url.pathname === "/api/v1/admin/tools" && method === "GET") {
          return jsonResponse(listResponse(toolsList, 1, 20, 2));
        }
        if (
          url.pathname === `/api/v1/admin/tools/${TOOL_A.tool_id}` &&
          method === "PATCH"
        ) {
          return await patchGate.promise;
        }
        if (
          url.pathname === "/api/v1/admin/tools/batch-main-agent-binding" &&
          method === "PATCH"
        ) {
          batchBindingBody = JSON.parse(String(init?.body ?? "{}")) as Record<
            string,
            unknown
          >;
          const nextBound = Boolean(batchBindingBody.bound_to_main_agent);
          toolsList = toolsList.map((item) => ({
            ...item,
            bound_to_main_agent: nextBound,
          }));
          return jsonResponse({
            items: toolsList,
            updated_count: toolsList.length,
          });
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      }),
    );
    const user = userEvent.setup();

    renderApp("/admin/tools");

    const bindSwitchA = await screen.findByRole("switch", {
      name: `${TOOL_A.function_name} 绑定主 Agent`,
    });
    expect(bindSwitchA).toHaveAttribute("aria-checked", "false");

    await user.click(bindSwitchA);
    await waitFor(() => {
      expect(bindSwitchA).toHaveAttribute("aria-checked", "true");
    });

    patchGate.resolve(
      jsonResponse({ detail: "mcp_tool_policy_invalid" }, 422),
    );
    expect(
      await screen.findByText(/主 Agent 绑定保存失败，界面已恢复服务端原状态/),
    ).toBeInTheDocument();
    await waitFor(() => {
      expect(bindSwitchA).toHaveAttribute("aria-checked", "false");
    });

    await user.click(screen.getByRole("checkbox", { name: "全选当前页工具" }));
    await user.click(screen.getByRole("button", { name: "批量绑定主 Agent" }));

    await waitFor(() => {
      expect(bindSwitchA).toHaveAttribute("aria-checked", "true");
    });
    expect(batchBindingBody).toEqual({
      bound_to_main_agent: true,
      tool_ids: [TOOL_A.tool_id, TOOL_B.tool_id],
    });
  });

  it("支持按 MCP 服务筛选工具列表", async () => {
    const requestedServerIds: Array<string | null> = [];
    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = requestUrl(input);
        const method = (init?.method ?? "GET").toUpperCase();
        if (url.pathname === "/api/v1/auth/me") {
          return jsonResponse(TEST_ADMIN);
        }
        if (url.pathname === "/api/v1/admin/mcp/servers") {
          return jsonResponse(
            listResponse(
              [
                makeMcpServer({ id: "mcp-1", name: "HR 服务" }),
                makeMcpServer({ id: "mcp-2", name: "CRM 服务" }),
              ],
              1,
              100,
              2,
            ),
          );
        }
        if (url.pathname === "/api/v1/admin/tools" && method === "GET") {
          const sid = url.searchParams.get("server_id");
          requestedServerIds.push(sid);
          const all = [TOOL_A, TOOL_B];
          const filtered = sid ? all.filter((item) => item.server_id === sid) : all;
          return jsonResponse(listResponse(filtered, 1, 20, filtered.length));
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      }),
    );
    const user = userEvent.setup();

    renderApp("/admin/tools");

    await screen.findByText(TOOL_A.function_name);
    expect(screen.getByText(TOOL_B.function_name)).toBeInTheDocument();

    await user.click(screen.getByRole("combobox", { name: "按 MCP 服务筛选" }));
    await user.click(await screen.findByRole("option", { name: "CRM 服务" }));

    await waitFor(() => {
      expect(requestedServerIds).toContain("mcp-2");
    });
    expect(screen.queryByText(TOOL_A.function_name)).not.toBeInTheDocument();
    expect(screen.getByText(TOOL_B.function_name)).toBeInTheDocument();
  });

  it("不同写入操作失败时会互清旧错误提示，避免旧错误遮蔽新错误", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = requestUrl(input);
        const method = (init?.method ?? "GET").toUpperCase();
        if (url.pathname === "/api/v1/auth/me") {
          return jsonResponse(TEST_ADMIN);
        }
        if (url.pathname === "/api/v1/admin/mcp/servers") {
          return jsonResponse(
            listResponse([makeMcpServer({ id: "mcp-1", name: "HR 服务" })], 1, 100, 1),
          );
        }
        if (url.pathname === "/api/v1/admin/tools" && method === "GET") {
          return jsonResponse(listResponse([TOOL_A, TOOL_B], 1, 20, 2));
        }
        if (
          url.pathname === `/api/v1/admin/tools/${TOOL_A.tool_id}` &&
          method === "PATCH"
        ) {
          return jsonResponse({ detail: "mcp_tool_policy_invalid" }, 422);
        }
        if (
          url.pathname === "/api/v1/admin/tools/batch-main-agent-binding" &&
          method === "PATCH"
        ) {
          return jsonResponse({ detail: "mcp_tool_policy_invalid" }, 422);
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      }),
    );
    const user = userEvent.setup();

    renderApp("/admin/tools");

    const approvalSwitchA = await screen.findByRole("switch", {
      name: `${TOOL_A.function_name} 需要审批`,
    });
    const bindSwitchA = screen.getByRole("switch", {
      name: `${TOOL_A.function_name} 绑定主 Agent`,
    });

    // 1. 切换审批开关失败，显示审批策略错误
    await user.click(approvalSwitchA);
    expect(
      await screen.findByText(/审批策略保存失败，界面已恢复服务端原状态/),
    ).toBeInTheDocument();

    // 2. 切换主 Agent 绑定开关失败，旧审批错误被清除并展示绑定错误
    await user.click(bindSwitchA);
    expect(
      await screen.findByText(/主 Agent 绑定保存失败，界面已恢复服务端原状态/),
    ).toBeInTheDocument();
    expect(
      screen.queryByText(/审批策略保存失败，界面已恢复服务端原状态/),
    ).not.toBeInTheDocument();

    // 3. 批量操作失败，旧绑定错误被清除并展示批量错误
    await user.click(screen.getByRole("checkbox", { name: "全选当前页工具" }));
    await user.click(screen.getByRole("button", { name: "批量绑定主 Agent" }));
    expect(await screen.findByText(/批量操作保存失败/)).toBeInTheDocument();
    expect(
      screen.queryByText(/主 Agent 绑定保存失败，界面已恢复服务端原状态/),
    ).not.toBeInTheDocument();
  });

  it("超过 100 个 MCP 服务时自动翻页拉取全部服务", async () => {
    const requestedServerPages: string[] = [];
    const requestedToolServerIds: Array<string | null> = [];
    const firstPageServers = Array.from({ length: 100 }, (_, index) =>
      makeMcpServer({
        id: `mcp-${index + 1}`,
        name: `服务 ${index + 1}`,
      }),
    );
    const secondPageServer = makeMcpServer({
      id: "mcp-101",
      name: "第 101 个服务",
    });

    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = requestUrl(input);
        const method = (init?.method ?? "GET").toUpperCase();
        if (url.pathname === "/api/v1/auth/me") {
          return jsonResponse(TEST_ADMIN);
        }
        if (url.pathname === "/api/v1/admin/mcp/servers") {
          const page = url.searchParams.get("page") ?? "1";
          const pageSize = url.searchParams.get("page_size") ?? "100";
          requestedServerPages.push(`${page}:${pageSize}`);
          if (page === "1") {
            return jsonResponse(listResponse(firstPageServers, 1, 100, 101));
          }
          return jsonResponse(listResponse([secondPageServer], 2, 100, 101));
        }
        if (url.pathname === "/api/v1/admin/tools" && method === "GET") {
          const sid = url.searchParams.get("server_id");
          requestedToolServerIds.push(sid);
          return jsonResponse(listResponse([TOOL_A], 1, 20, 1));
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      }),
    );
    const user = userEvent.setup();

    renderApp("/admin/tools");

    await screen.findByText(TOOL_A.function_name);
    await waitFor(() => {
      expect(requestedServerPages).toEqual(["1:100", "2:100"]);
    });

    await user.click(screen.getByRole("combobox", { name: "按 MCP 服务筛选" }));
    await user.click(
      await screen.findByRole("option", { name: "第 101 个服务" }),
    );

    await waitFor(() => {
      expect(requestedToolServerIds).toContain("mcp-101");
    });
  });

  it("MCP 服务筛选列表加载失败时显示提示并支持重试恢复", async () => {
    let serverCallCount = 0;
    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = requestUrl(input);
        const method = (init?.method ?? "GET").toUpperCase();
        if (url.pathname === "/api/v1/auth/me") {
          return jsonResponse(TEST_ADMIN);
        }
        if (url.pathname === "/api/v1/admin/mcp/servers") {
          serverCallCount += 1;
          if (serverCallCount === 1) {
            return jsonResponse({ detail: "server_list_unavailable" }, 500);
          }
          return jsonResponse(
            listResponse(
              [makeMcpServer({ id: "mcp-2", name: "CRM 服务" })],
              1,
              100,
              1,
            ),
          );
        }
        if (url.pathname === "/api/v1/admin/tools" && method === "GET") {
          return jsonResponse(listResponse([TOOL_A], 1, 20, 1));
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      }),
    );
    const user = userEvent.setup();

    renderApp("/admin/tools");

    expect(
      await screen.findByText(/MCP 服务筛选列表加载失败/),
    ).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "重试" }));

    await waitFor(() => {
      expect(
        screen.queryByText(/MCP 服务筛选列表加载失败/),
      ).not.toBeInTheDocument();
    });

    await user.click(screen.getByRole("combobox", { name: "按 MCP 服务筛选" }));
    expect(
      await screen.findByRole("option", { name: "CRM 服务" }),
    ).toBeInTheDocument();
  });

  it("URL 携带未知或已删除 server_id 时下拉框展示兜底项", async () => {
    const requestedToolServerIds: Array<string | null> = [];
    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = requestUrl(input);
        const method = (init?.method ?? "GET").toUpperCase();
        if (url.pathname === "/api/v1/auth/me") {
          return jsonResponse(TEST_ADMIN);
        }
        if (url.pathname === "/api/v1/admin/mcp/servers") {
          return jsonResponse(
            listResponse(
              [makeMcpServer({ id: "mcp-1", name: "HR 服务" })],
              1,
              100,
              1,
            ),
          );
        }
        if (url.pathname === "/api/v1/admin/tools" && method === "GET") {
          const sid = url.searchParams.get("server_id");
          requestedToolServerIds.push(sid);
          return jsonResponse(listResponse([], 1, 20, 0));
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      }),
    );
    const user = userEvent.setup();

    renderApp("/admin/tools?server_id=mcp-deleted");

    const filterTrigger = await screen.findByRole("combobox", {
      name: "按 MCP 服务筛选",
    });
    await waitFor(() => {
      expect(filterTrigger).toHaveTextContent("未匹配服务（mcp-deleted）");
    });

    await user.click(filterTrigger);
    await user.click(
      await screen.findByRole("option", { name: "全部 MCP 服务" }),
    );

    await waitFor(() => {
      expect(requestedToolServerIds).toContain(null);
    });
  });
});
