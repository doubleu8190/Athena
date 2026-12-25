import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";

import {
  FakeSseStream,
  createSseStreamResponse,
} from "../../test/fakeSseStream";
import {
  getRequestUrl,
  listResponse,
  makeSession,
  PROJECT_A,
  TEST_USER,
} from "../../test/fixtures";
import { jsonResponse, renderApp } from "../../test/testUtils";
import type { Run } from "./model";

function makeRun(overrides: Partial<Run> = {}): Run {
  return {
    id: "run-parent-1",
    session_id: "session-1",
    status: "waiting_for_subagents",
    trigger_message_id: "msg-user-1",
    context_cutoff_sequence: 1,
    retry_of_run_id: null,
    model_profile_id: "model-1",
    model_snapshot: {
      id: "model-1",
      model: "atlas-main",
      name: "主力模型",
      scenario_label: null,
      supports_vision: false,
      version: 1,
    },
    event_sequence: 3,
    execution_epoch: 1,
    queued_at: "2026-11-16T00:00:00Z",
    first_started_at: "2026-11-16T00:00:01Z",
    finished_at: null,
    created_at: "2026-11-16T00:00:00Z",
    updated_at: "2026-11-16T00:00:02Z",
    cancel_requested_at: null,
    error_code: null,
    response_message_id: null,
    assistant_message_id: null,
    usage: {
      input_tokens: 100,
      output_tokens: 40,
      total_tokens: 140,
      complete: false,
      attempts: [],
      answer_tokens: null,
      compression_tokens: null,
    },
    pending_input: null,
    pending_interactions: [],
    pending_approvals: [],
    skill_snapshot: null,
    input_file_ids: [],
    knowledge_base_ids: null,
    parent_run_id: null,
    root_run_id: null,
    parent_protocol_tool_call_id: null,
    depth: 0,
    subagent_profile_id: null,
    subagent_slug: null,
    subagent_name: null,
    subagent_tasks: [],
    pending_subagent_inputs: [],
    pending_subagent_approvals: [],
    input_interactions: [],
    replayed: false,
    retry_warning: null,
    ...overrides,
  };
}

afterEach(() => {
  FakeSseStream.instances = [];
});

describe("Chat 子智能体与并发 HITL 交互", () => {
  it("展示子任务进度面板并按需加载子 Run 执行轨迹", async () => {
    const session = makeSession({
      id: "session-1",
      project_id: PROJECT_A.id,
      title: "多智能体调研",
    });
    const parentRun = makeRun({
      subagent_tasks: [
        {
          sub_run_id: "sub-run-1",
          parent_protocol_tool_call_id: "call-1",
          subagent_profile_id: "prof-1",
          subagent_slug: "research_assistant",
          subagent_name: "调研助手",
          task_index: 1,
          task_summary: "检索 2024 年行业报告",
          status: "completed",
          error_code: null,
          created_at: "2026-11-16T00:00:01Z",
          first_started_at: "2026-11-16T00:00:02Z",
          finished_at: "2026-11-16T00:00:05Z",
        },
        {
          sub_run_id: "sub-run-2",
          parent_protocol_tool_call_id: "call-2",
          subagent_profile_id: "prof-2",
          subagent_slug: "code_helper",
          subagent_name: "代码助手",
          task_index: 2,
          task_summary: "检查仓库构建脚本",
          status: "failed",
          error_code: "execution_timeout",
          created_at: "2026-11-16T00:00:01Z",
          first_started_at: "2026-11-16T00:00:02Z",
          finished_at: "2026-11-16T00:00:10Z",
        },
      ],
    });
    const subRun1 = makeRun({
      id: "sub-run-1",
      status: "completed",
      event_sequence: 5,
      execution_epoch: 1,
    });

    const fetchMock = vi.fn(
      async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = new URL(getRequestUrl(input), "http://localhost");
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_USER);
        }
        if (url.pathname === "/api/v1/projects") {
          return jsonResponse({ items: [PROJECT_A] });
        }
        if (url.pathname === "/api/v1/sessions") {
          return jsonResponse(listResponse([session], 1, 20, 1));
        }
        if (url.pathname === "/api/v1/sessions/session-1") {
          return jsonResponse(session);
        }
        if (url.pathname === "/api/v1/sessions/session-1/messages") {
          return jsonResponse({
            items: [
              {
                id: "msg-user-1",
                session_id: "session-1",
                role: "user",
                status: "completed",
                sequence: 1,
                parts: [{ type: "text", text: "请同时分析 2024 和 2025 年财报" }],
                reply_to_message_id: null,
                run_id: "run-parent-1",
                created_at: "2026-11-16T00:00:00Z",
                completed_at: "2026-11-16T00:00:00Z",
              },
            ],
            next_before_sequence: null,
          });
        }
        if (url.pathname === "/api/v1/sessions/session-1/files") {
          return jsonResponse({ items: [], next_cursor: null });
        }
        if (url.pathname === "/api/v1/skills") {
          return jsonResponse({ items: [] });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs") {
          return jsonResponse({ items: [parentRun], next_cursor: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/run-parent-1") {
          return jsonResponse(parentRun);
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/run-parent-1/tool-calls"
        ) {
          return jsonResponse({ items: [], next_after_ordinal: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/sub-run-1") {
          return jsonResponse(subRun1);
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/sub-run-1/tool-calls"
        ) {
          return jsonResponse({
            items: [
              {
                id: "tc-1",
                protocol_tool_call_id: "call-k1",
                ordinal: 1,
                tool_id: "builtin_knowledge_search",
                tool_kind: "builtin",
                function_name: "knowledge_search",
                status: "completed",
                started_at: "2026-11-16T00:00:02Z",
                finished_at: "2026-11-16T00:00:03Z",
                duration_ms: 420,
                error_code: null,
                truncated: false,
              },
            ],
            next_after_ordinal: null,
          });
        }
        if (url.pathname.endsWith("/stream") && method === "GET") {
          return createSseStreamResponse(url.pathname, init);
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      },
    );
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp("/chat/session-1");

    expect(
      await screen.findByText("协作任务"),
    ).toBeInTheDocument();
    expect(screen.getByText("1/2 已完成")).toBeInTheDocument();
    expect(screen.getByText("调研助手")).toBeInTheDocument();
    expect(screen.getByText("代码助手")).toBeInTheDocument();
    // 隐藏底层 slug / run_id / 裸错误码，向员工展示清晰中文原因
    expect(screen.queryByText("research_assistant")).not.toBeInTheDocument();
    expect(screen.queryByText("sub-run-1")).not.toBeInTheDocument();
    expect(
      screen.getByText("任务处理耗时超出上限，您可以稍后重新执行。"),
    ).toBeInTheDocument();

    const expandButtons = screen.getAllByRole("button", { name: "查看详情" });
    await user.click(expandButtons[0]);

    expect(
      await screen.findByText("查阅企业知识库"),
    ).toBeInTheDocument();
    expect(screen.getByText("420 ms")).toBeInTheDocument();
  });

  it("多子 Run 并发提问队列支持切换目标并精确路由提交", async () => {
    const session = makeSession({
      id: "session-1",
      project_id: PROJECT_A.id,
      title: "并发提问测试",
    });
    let parentRun = makeRun({
      pending_subagent_inputs: [
        {
          sub_run_id: "sub-run-1",
          subagent_slug: "research_assistant",
          subagent_name: "调研助手",
          task_index: 1,
          task_summary: "检索 2024 年行业报告",
          input_request_id: "req-1",
          question_message_id: "q-1",
          question_text: "请确认调研的时间范围？",
          created_at: "2026-11-16T00:00:03Z",
        },
        {
          sub_run_id: "sub-run-2",
          subagent_slug: "code_helper",
          subagent_name: "代码助手",
          task_index: 2,
          task_summary: "检查仓库构建脚本",
          input_request_id: "req-2",
          question_message_id: "q-2",
          question_text: "请确认目标仓库分支名称？",
          created_at: "2026-11-16T00:00:04Z",
        },
      ],
    });

    const submittedAnswerPaths: string[] = [];

    const fetchMock = vi.fn(
      async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = new URL(getRequestUrl(input), "http://localhost");
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_USER);
        }
        if (url.pathname === "/api/v1/projects") {
          return jsonResponse({ items: [PROJECT_A] });
        }
        if (url.pathname === "/api/v1/sessions") {
          return jsonResponse(listResponse([session], 1, 20, 1));
        }
        if (url.pathname === "/api/v1/sessions/session-1") {
          return jsonResponse(session);
        }
        if (url.pathname === "/api/v1/sessions/session-1/messages") {
          return jsonResponse({
            items: [
              {
                id: "msg-user-1",
                session_id: "session-1",
                role: "user",
                status: "completed",
                sequence: 1,
                parts: [{ type: "text", text: "请同时分析 2024 和 2025 年财报" }],
                reply_to_message_id: null,
                run_id: "run-parent-1",
                created_at: "2026-11-16T00:00:00Z",
                completed_at: "2026-11-16T00:00:00Z",
              },
            ],
            next_before_sequence: null,
          });
        }
        if (url.pathname === "/api/v1/sessions/session-1/files") {
          return jsonResponse({ items: [], next_cursor: null });
        }
        if (url.pathname === "/api/v1/skills") {
          return jsonResponse({ items: [] });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs") {
          return jsonResponse({ items: [parentRun], next_cursor: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/run-parent-1") {
          return jsonResponse(parentRun);
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/run-parent-1/tool-calls"
        ) {
          return jsonResponse({ items: [], next_after_ordinal: null });
        }
        if (
          url.pathname ===
            "/api/v1/sessions/session-1/runs/sub-run-2/interactions/submit" &&
          method === "POST"
        ) {
          submittedAnswerPaths.push(url.pathname);
          parentRun = {
            ...parentRun,
            pending_subagent_inputs: parentRun.pending_subagent_inputs?.filter(
              (item) => item.input_request_id !== "req-2",
            ),
          };
          return jsonResponse(
            makeRun({ id: "sub-run-2", status: "queued" }),
          );
        }
        if (url.pathname.endsWith("/stream") && method === "GET") {
          return createSseStreamResponse(url.pathname, init);
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      },
    );
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp("/chat/session-1");

    const dockRegion = await screen.findByRole("region", {
      name: "待处理交互",
    });
    expect(within(dockRegion).getByText("1 / 2")).toBeInTheDocument();
    // 默认选中队首
    expect(
      within(dockRegion).getByText("来自：#1 调研助手"),
    ).toBeInTheDocument();

    // 切换到第二个子智能体
    await user.click(
      within(dockRegion).getByRole("button", { name: "下一项切换" }),
    );
    expect(
      within(dockRegion).getByText("来自：#2 代码助手"),
    ).toBeInTheDocument();

    await user.type(
      within(dockRegion).getByPlaceholderText("请输入你的回答…"),
      "main 分支",
    );
    await user.click(within(dockRegion).getByRole("button", { name: "提交" }));

    await waitFor(() => {
      expect(submittedAnswerPaths).toEqual([
        "/api/v1/sessions/session-1/runs/sub-run-2/interactions/submit",
      ]);
    });

    // 提交后自动回落到剩余的调研助手提问
    expect(
      await within(dockRegion).findByText("来自：#1 调研助手"),
    ).toBeInTheDocument();
    expect(within(dockRegion).queryByText("1 / 2")).not.toBeInTheDocument();
  });

  it("按 sub_run_id 分组展示工具审批，提交互不阻塞", async () => {
    const session = makeSession({
      id: "session-1",
      project_id: PROJECT_A.id,
      title: "子智能体审批测试",
    });
    let parentRun = makeRun({
      pending_subagent_approvals: [
        {
          sub_run_id: "sub-run-1",
          subagent_slug: "research_assistant",
          subagent_name: "调研助手",
          task_index: 1,
          task_summary: "检索 2024 年行业报告",
          call_id: "call-a",
          batch_message_id: "msg-a",
          ordinal: 1,
          function_name: "mcp_search_docs",
          display_name: null,
          approval_summary: null,
          formatted_arguments: [],
          hidden_argument_count: 0,
          tool_kind: "mcp",
          approval_requested_at: "2026-11-16T00:00:03Z",
          safe_skill_projection: null,
        },
        {
          sub_run_id: "sub-run-2",
          subagent_slug: "code_helper",
          subagent_name: "代码助手",
          task_index: 2,
          task_summary: "检查仓库构建脚本",
          call_id: "call-b",
          batch_message_id: "msg-b",
          ordinal: 1,
          function_name: "mcp_write_file",
          display_name: null,
          approval_summary: null,
          formatted_arguments: [],
          hidden_argument_count: 0,
          tool_kind: "mcp",
          approval_requested_at: "2026-11-16T00:00:04Z",
          safe_skill_projection: null,
        },
      ],
    });

    const approvedCalls: string[] = [];

    const fetchMock = vi.fn(
      async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = new URL(getRequestUrl(input), "http://localhost");
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_USER);
        }
        if (url.pathname === "/api/v1/projects") {
          return jsonResponse({ items: [PROJECT_A] });
        }
        if (url.pathname === "/api/v1/sessions") {
          return jsonResponse(listResponse([session], 1, 20, 1));
        }
        if (url.pathname === "/api/v1/sessions/session-1") {
          return jsonResponse(session);
        }
        if (url.pathname === "/api/v1/sessions/session-1/messages") {
          return jsonResponse({
            items: [
              {
                id: "msg-user-1",
                session_id: "session-1",
                role: "user",
                status: "completed",
                sequence: 1,
                parts: [{ type: "text", text: "请同时分析 2024 和 2025 年财报" }],
                reply_to_message_id: null,
                run_id: "run-parent-1",
                created_at: "2026-11-16T00:00:00Z",
                completed_at: "2026-11-16T00:00:00Z",
              },
            ],
            next_before_sequence: null,
          });
        }
        if (url.pathname === "/api/v1/sessions/session-1/files") {
          return jsonResponse({ items: [], next_cursor: null });
        }
        if (url.pathname === "/api/v1/skills") {
          return jsonResponse({ items: [] });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs") {
          return jsonResponse({ items: [parentRun], next_cursor: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/run-parent-1") {
          return jsonResponse(parentRun);
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/run-parent-1/tool-calls"
        ) {
          return jsonResponse({ items: [], next_after_ordinal: null });
        }
        if (
          url.pathname ===
            "/api/v1/sessions/session-1/runs/sub-run-2/interactions/submit" &&
          method === "POST"
        ) {
          approvedCalls.push(url.pathname);
          parentRun = {
            ...parentRun,
            pending_subagent_approvals:
              parentRun.pending_subagent_approvals?.filter(
                (item) => item.call_id !== "call-b",
              ),
          };
          return jsonResponse(
            makeRun({ id: "sub-run-2", status: "queued" }),
          );
        }
        if (url.pathname.endsWith("/stream") && method === "GET") {
          return createSseStreamResponse(url.pathname, init);
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      },
    );
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp("/chat/session-1");

    const dockRegion = await screen.findByRole("region", {
      name: "待处理交互",
    });
    expect(
      within(dockRegion).getByText("来自：#1 调研助手"),
    ).toBeInTheDocument();
    await user.click(
      within(dockRegion).getByRole("button", { name: "下一项切换" }),
    );
    expect(
      within(dockRegion).getByText("来自：#2 代码助手"),
    ).toBeInTheDocument();

    await user.click(
      within(dockRegion).getByRole("button", { name: /确认执行/ }),
    );
    await user.click(within(dockRegion).getByRole("button", { name: "提交" }));

    await waitFor(() => {
      expect(approvedCalls).toEqual([
        "/api/v1/sessions/session-1/runs/sub-run-2/interactions/submit",
      ]);
    });
  });

  it("waiting_for_subagents 状态锁定普通发送并支持停止取消", async () => {
    const session = makeSession({
      id: "session-1",
      project_id: PROJECT_A.id,
      title: "等待子任务测试",
    });
    let parentRun = makeRun({
      status: "waiting_for_subagents",
    });
    let cancelCalled = false;

    const fetchMock = vi.fn(
      async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = new URL(getRequestUrl(input), "http://localhost");
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_USER);
        }
        if (url.pathname === "/api/v1/projects") {
          return jsonResponse({ items: [PROJECT_A] });
        }
        if (url.pathname === "/api/v1/sessions") {
          return jsonResponse(listResponse([session], 1, 20, 1));
        }
        if (url.pathname === "/api/v1/sessions/session-1") {
          return jsonResponse(session);
        }
        if (url.pathname === "/api/v1/sessions/session-1/messages") {
          return jsonResponse({
            items: [
              {
                id: "msg-user-1",
                session_id: "session-1",
                role: "user",
                status: "completed",
                sequence: 1,
                parts: [{ type: "text", text: "请同时分析 2024 和 2025 年财报" }],
                reply_to_message_id: null,
                run_id: "run-parent-1",
                created_at: "2026-11-16T00:00:00Z",
                completed_at: "2026-11-16T00:00:00Z",
              },
            ],
            next_before_sequence: null,
          });
        }
        if (url.pathname === "/api/v1/sessions/session-1/files") {
          return jsonResponse({ items: [], next_cursor: null });
        }
        if (url.pathname === "/api/v1/skills") {
          return jsonResponse({ items: [] });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs") {
          return jsonResponse({ items: [parentRun], next_cursor: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/run-parent-1") {
          return jsonResponse(parentRun);
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/run-parent-1/tool-calls"
        ) {
          return jsonResponse({ items: [], next_after_ordinal: null });
        }
        if (
          url.pathname ===
            "/api/v1/sessions/session-1/runs/run-parent-1/cancel" &&
          method === "POST"
        ) {
          cancelCalled = true;
          parentRun = { ...parentRun, status: "cancelled" };
          return jsonResponse(parentRun);
        }
        if (url.pathname.endsWith("/stream") && method === "GET") {
          return createSseStreamResponse(url.pathname, init);
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      },
    );
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp("/chat/session-1");

    expect(
      await screen.findByText(
        "正在等待子智能体完成任务，完成后将自动继续回复；您可随时点击停止以取消任务",
      ),
    ).toBeInTheDocument();

    const submitButton = screen.getByRole("button", {
      name: "等待子智能体完成…",
    });
    expect(submitButton).toBeDisabled();

    await user.click(screen.getByRole("button", { name: "停止任务" }));
    await waitFor(() => {
      expect(cancelCalled).toBe(true);
    });
  });

  it("同一 Subagent 并发派发 2 个任务并提出相同问题时可通过序号与 task_summary 区分路由", async () => {
    const session = makeSession({
      id: "session-1",
      project_id: PROJECT_A.id,
      title: "同源并发任务区分测试",
    });
    let parentRun = makeRun({
      subagent_tasks: [
        {
          sub_run_id: "sub-run-1",
          parent_protocol_tool_call_id: "call-1",
          subagent_profile_id: "prof-1",
          subagent_slug: "researcher",
          subagent_name: "调研员",
          task_index: 1,
          task_summary: "分析 2024 年财报",
          status: "waiting_for_user_action",
          error_code: null,
          created_at: "2026-11-16T00:00:01Z",
          first_started_at: "2026-11-16T00:00:02Z",
          finished_at: null,
        },
        {
          sub_run_id: "sub-run-2",
          parent_protocol_tool_call_id: "call-2",
          subagent_profile_id: "prof-1",
          subagent_slug: "researcher",
          subagent_name: "调研员",
          task_index: 2,
          task_summary: "分析 2025 年财报",
          status: "waiting_for_user_action",
          error_code: null,
          created_at: "2026-11-16T00:00:01Z",
          first_started_at: "2026-11-16T00:00:02Z",
          finished_at: null,
        },
      ],
      pending_subagent_inputs: [
        {
          sub_run_id: "sub-run-1",
          subagent_slug: "researcher",
          subagent_name: "调研员",
          task_index: 1,
          task_summary: "分析 2024 年财报",
          input_request_id: "req-1",
          question_message_id: "q-1",
          question_text: "请确认口径范围？",
          created_at: "2026-11-16T00:00:03Z",
        },
        {
          sub_run_id: "sub-run-2",
          subagent_slug: "researcher",
          subagent_name: "调研员",
          task_index: 2,
          task_summary: "分析 2025 年财报",
          input_request_id: "req-2",
          question_message_id: "q-2",
          question_text: "请确认口径范围？",
          created_at: "2026-11-16T00:00:04Z",
        },
      ],
    });

    const submittedPaths: string[] = [];

    const fetchMock = vi.fn(
      async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = new URL(getRequestUrl(input), "http://localhost");
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_USER);
        }
        if (url.pathname === "/api/v1/projects") {
          return jsonResponse({ items: [PROJECT_A] });
        }
        if (url.pathname === "/api/v1/sessions") {
          return jsonResponse(listResponse([session], 1, 20, 1));
        }
        if (url.pathname === "/api/v1/sessions/session-1") {
          return jsonResponse(session);
        }
        if (url.pathname === "/api/v1/sessions/session-1/messages") {
          return jsonResponse({
            items: [
              {
                id: "msg-user-1",
                session_id: "session-1",
                role: "user",
                status: "completed",
                sequence: 1,
                parts: [{ type: "text", text: "请同时分析 2024 和 2025 年财报" }],
                reply_to_message_id: null,
                run_id: "run-parent-1",
                created_at: "2026-11-16T00:00:00Z",
                completed_at: "2026-11-16T00:00:00Z",
              },
            ],
            next_before_sequence: null,
          });
        }
        if (url.pathname === "/api/v1/sessions/session-1/files") {
          return jsonResponse({ items: [], next_cursor: null });
        }
        if (url.pathname === "/api/v1/skills") {
          return jsonResponse({ items: [] });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs") {
          return jsonResponse({ items: [parentRun], next_cursor: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/run-parent-1") {
          return jsonResponse(parentRun);
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/run-parent-1/tool-calls"
        ) {
          return jsonResponse({ items: [], next_after_ordinal: null });
        }
        if (
          url.pathname ===
            "/api/v1/sessions/session-1/runs/sub-run-2/interactions/submit" &&
          method === "POST"
        ) {
          submittedPaths.push(url.pathname);
          parentRun = {
            ...parentRun,
            pending_subagent_inputs: parentRun.pending_subagent_inputs?.filter(
              (item) => item.input_request_id !== "req-2",
            ),
          };
          return jsonResponse(
            makeRun({ id: "sub-run-2", status: "queued" }),
          );
        }
        if (url.pathname.endsWith("/stream") && method === "GET") {
          return createSseStreamResponse(url.pathname, init);
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      },
    );
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp("/chat/session-1");

    const dockRegion = await screen.findByRole("region", {
      name: "待处理交互",
    });
    expect(
      within(dockRegion).getByText("来自：#1 调研员"),
    ).toBeInTheDocument();
    expect(
      within(dockRegion).getByText(/分析 2024 年财报/),
    ).toBeInTheDocument();

    // 切换到 #2
    await user.click(
      within(dockRegion).getByRole("button", { name: "下一项切换" }),
    );
    expect(
      within(dockRegion).getByText("来自：#2 调研员"),
    ).toBeInTheDocument();
    expect(
      within(dockRegion).getByText(/分析 2025 年财报/),
    ).toBeInTheDocument();

    await user.type(
      within(dockRegion).getByPlaceholderText("请输入你的回答…"),
      "合并报表口径",
    );
    await user.click(within(dockRegion).getByRole("button", { name: "提交" }));

    await waitFor(() => {
      expect(submittedPaths).toEqual([
        "/api/v1/sessions/session-1/runs/sub-run-2/interactions/submit",
      ]);
    });

    // 主聊天消息区保持隔离，不插入子任务的回答文本
    const messageHistory = screen.getByRole("region", { name: "消息历史" });
    expect(
      await within(messageHistory).findByText("请同时分析 2024 和 2025 年财报"),
    ).toBeInTheDocument();
    expect(within(messageHistory).queryByText("合并报表口径")).toBeNull();
  });

  it("展开已完成且有问答记录的子任务详情时展示提问与回答，即使 tool_calls 为空", async () => {
    const session = makeSession({
      id: "session-1",
      project_id: PROJECT_A.id,
      title: "子任务问答回看",
    });
    const parentRun = makeRun({
      status: "completed",
      subagent_tasks: [
        {
          sub_run_id: "sub-run-qa-1",
          parent_protocol_tool_call_id: "call-qa-1",
          subagent_profile_id: "prof-1",
          subagent_slug: "researcher",
          subagent_name: "调研员",
          task_index: 1,
          task_summary: "核对关键指标定义",
          status: "completed",
          error_code: null,
          created_at: "2026-11-16T00:00:01Z",
          first_started_at: "2026-11-16T00:00:02Z",
          finished_at: "2026-11-16T00:00:08Z",
        },
      ],
    });
    const subRunWithInteractions = makeRun({
      id: "sub-run-qa-1",
      status: "completed",
      event_sequence: 4,
      input_interactions: [
        {
          input_request_id: "req-qa-1",
          status: "answered",
          question_text: "请确认指标是否包含海外子公司？",
          answer_text: "包含全部海外子公司。",
          created_at: "2026-11-16T00:00:03Z",
          answered_at: "2026-11-16T00:00:06Z",
        },
      ],
    });

    const fetchMock = vi.fn(
      async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = new URL(getRequestUrl(input), "http://localhost");
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_USER);
        }
        if (url.pathname === "/api/v1/projects") {
          return jsonResponse({ items: [PROJECT_A] });
        }
        if (url.pathname === "/api/v1/sessions") {
          return jsonResponse(listResponse([session], 1, 20, 1));
        }
        if (url.pathname === "/api/v1/sessions/session-1") {
          return jsonResponse(session);
        }
        if (url.pathname === "/api/v1/sessions/session-1/messages") {
          return jsonResponse({ items: [], next_before_sequence: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/files") {
          return jsonResponse({ items: [], next_cursor: null });
        }
        if (url.pathname === "/api/v1/skills") {
          return jsonResponse({ items: [] });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs") {
          return jsonResponse({ items: [parentRun], next_cursor: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/run-parent-1") {
          return jsonResponse(parentRun);
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/run-parent-1/tool-calls"
        ) {
          return jsonResponse({ items: [], next_after_ordinal: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/sub-run-qa-1") {
          return jsonResponse(subRunWithInteractions);
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/sub-run-qa-1/tool-calls"
        ) {
          return jsonResponse({ items: [], next_after_ordinal: null });
        }
        if (url.pathname.endsWith("/stream") && method === "GET") {
          return createSseStreamResponse(url.pathname, init);
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      },
    );
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp("/chat/session-1");

    const progress = await screen.findByRole("region", {
      name: "执行进度",
    });
    await user.click(
      within(progress).getByRole("button", { name: /已完成 1 个步骤/ }),
    );
    await user.click(
      await within(progress).findByRole("button", { name: "查看详情" }),
    );

    const drawer = await screen.findByRole("dialog", {
      name: /协作任务详情/,
    });
    expect(
      await within(drawer).findByText("补充问答记录"),
    ).toBeInTheDocument();
    expect(within(drawer).getByText("已回答")).toBeInTheDocument();
    expect(
      within(drawer).getByText("请确认指标是否包含海外子公司？"),
    ).toBeInTheDocument();
    expect(
      within(drawer).getByText("包含全部海外子公司。"),
    ).toBeInTheDocument();
    expect(within(drawer).queryByText(/暂无执行步骤/)).toBeNull();
  });

  it("展开 waiting_for_input 子任务后提交定向回答，即使返回空 input_interactions 也不丢失问答记录并刷新详情", async () => {
    const session = makeSession({
      id: "session-1",
      project_id: PROJECT_A.id,
      title: "展开态回答缓存回归",
    });
    let parentRun = makeRun({
      status: "waiting_for_subagents",
      subagent_tasks: [
        {
          sub_run_id: "sub-run-1",
          parent_protocol_tool_call_id: "call-1",
          subagent_profile_id: "prof-1",
          subagent_slug: "researcher",
          subagent_name: "调研员",
          task_index: 1,
          task_summary: "核对关键指标定义",
          status: "waiting_for_user_action",
          error_code: null,
          pending_interactions: [
            {
              id: "req-1",
              type: "user_input",
              protocol_tool_call_id: null,
              tool_name: "request_user_input",
              approval_payload: null,
              input_payload: {
                input_request_id: "req-1",
                question_message_id: "q-1",
                question_text: "请确认是否包含海外子公司？",
                options: [],
                allow_multiple: false,
                created_at: "2026-11-16T00:00:03Z",
              },
            },
          ],
          created_at: "2026-11-16T00:00:01Z",
          first_started_at: "2026-11-16T00:00:02Z",
          finished_at: null,
        },
      ],
      pending_subagent_inputs: [
        {
          sub_run_id: "sub-run-1",
          subagent_slug: "researcher",
          subagent_name: "调研员",
          task_index: 1,
          task_summary: "核对关键指标定义",
          input_request_id: "req-1",
          question_message_id: "q-1",
          question_text: "请确认是否包含海外子公司？",
          created_at: "2026-11-16T00:00:03Z",
        },
      ],
    });

    let subRunDetailCalls = 0;
    let answered = false;

    const fetchMock = vi.fn(
      async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = new URL(getRequestUrl(input), "http://localhost");
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_USER);
        }
        if (url.pathname === "/api/v1/projects") {
          return jsonResponse({ items: [PROJECT_A] });
        }
        if (url.pathname === "/api/v1/sessions") {
          return jsonResponse(listResponse([session], 1, 20, 1));
        }
        if (url.pathname === "/api/v1/sessions/session-1") {
          return jsonResponse(session);
        }
        if (url.pathname === "/api/v1/sessions/session-1/messages") {
          return jsonResponse({ items: [], next_before_sequence: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/files") {
          return jsonResponse({ items: [], next_cursor: null });
        }
        if (url.pathname === "/api/v1/skills") {
          return jsonResponse({ items: [] });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs") {
          return jsonResponse({ items: [parentRun], next_cursor: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/run-parent-1") {
          return jsonResponse(parentRun);
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/run-parent-1/tool-calls"
        ) {
          return jsonResponse({ items: [], next_after_ordinal: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/sub-run-1") {
          subRunDetailCalls += 1;
          return jsonResponse(
            makeRun({
              id: "sub-run-1",
              status: answered ? "queued" : "waiting_for_user_action",
              event_sequence: answered ? 4 : 3,
              pending_interactions: answered
                ? []
                : [
                    {
                      id: "req-1",
                      type: "user_input",
                      protocol_tool_call_id: null,
                      tool_name: "request_user_input",
                      approval_payload: null,
                      input_payload: {
                        input_request_id: "req-1",
                        question_message_id: "q-1",
                        question_text: "请确认是否包含海外子公司？",
                        options: [],
                        allow_multiple: false,
                        created_at: "2026-11-16T00:00:03Z",
                      },
                    },
                  ],
              input_interactions: [
                {
                  input_request_id: "req-1",
                  status: answered ? "answered" : "pending",
                  question_text: "请确认是否包含海外子公司？",
                  answer_text: answered ? "包含海外子公司" : null,
                  created_at: "2026-11-16T00:00:03Z",
                  answered_at: answered ? "2026-11-16T00:00:05Z" : null,
                },
              ],
            }),
          );
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/sub-run-1/tool-calls"
        ) {
          return jsonResponse({ items: [], next_after_ordinal: null });
        }
        if (
          url.pathname ===
            "/api/v1/sessions/session-1/runs/sub-run-1/interactions/submit" &&
          method === "POST"
        ) {
          answered = true;
          parentRun = {
            ...parentRun,
            pending_subagent_inputs: [],
          };
          // 模拟服务端 answer 接口返回的精简 Run 中 input_interactions 为空数组
          return jsonResponse(
            makeRun({
              id: "sub-run-1",
              status: "queued",
              event_sequence: 4,
              input_interactions: [],
            }),
          );
        }
        if (url.pathname.endsWith("/stream") && method === "GET") {
          return createSseStreamResponse(url.pathname, init);
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      },
    );
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp("/chat/session-1");

    // 1. 先展开子任务详情并看到待回答的提问
    const progress = await screen.findByRole("region", {
      name: "执行进度",
    });
    await user.click(
      await within(progress).findByRole("button", { name: "查看详情" }),
    );
    const drawer = await screen.findByRole("dialog", {
      name: /协作任务详情/,
    });
    expect(await within(drawer).findByText("待回答")).toBeInTheDocument();
    expect(
      within(drawer).getByText("请确认是否包含海外子公司？"),
    ).toBeInTheDocument();

    // 2. 点击「前往补充」关闭侧边栏并在停靠卡片内提交定向回答
    await user.click(within(drawer).getByRole("button", { name: "前往补充" }));
    const dockRegion = await screen.findByRole("region", {
      name: "待处理交互",
    });
    await user.type(
      within(dockRegion).getByPlaceholderText("请输入你的回答…"),
      "包含海外子公司",
    );
    await user.click(within(dockRegion).getByRole("button", { name: "提交" }));

    // 3. 重新打开侧边栏，展示已回答内容且不退化为空态，同时触发子 Run 详情刷新
    await user.click(
      await within(progress).findByRole("button", { name: "查看详情" }),
    );
    const reopenedDrawer = await screen.findByRole("dialog", {
      name: /协作任务详情/,
    });
    expect(
      await within(reopenedDrawer).findByText("已回答"),
    ).toBeInTheDocument();
    expect(
      within(reopenedDrawer).getByText("包含海外子公司"),
    ).toBeInTheDocument();
    expect(
      within(reopenedDrawer).queryByText(/暂无执行步骤或问答记录/),
    ).toBeNull();
    await waitFor(() => {
      expect(subRunDetailCalls).toBeGreaterThanOrEqual(2);
    });
  }, 15_000);

  it("按轮次内联归组协作任务、隐藏重复委派行、展示实时动作与思考结果摘要，并支持前往补充联动", async () => {
    const session = makeSession({
      id: "session-1",
      project_id: PROJECT_A.id,
      title: "轮次归组与实时展示测试",
    });
    const parentRun = makeRun({
      status: "waiting_for_subagents",
      subagent_tasks: [
        {
          sub_run_id: "sub-run-done",
          parent_protocol_tool_call_id: "call-disp-1",
          subagent_profile_id: "prof-1",
          subagent_slug: "researcher",
          subagent_name: "调研助手",
          task_index: 1,
          task_summary: "整理 2025 财报要点",
          status: "completed",
          error_code: null,
          created_at: "2026-11-16T00:00:01Z",
          first_started_at: "2026-11-16T00:00:02Z",
          finished_at: "2026-11-16T00:00:06Z",
          completed_tool_count: 1,
          total_tool_count: 1,
          active_tool_display_name: null,
          active_tool_count: 0,
          has_reasoning: true,
        },
        {
          sub_run_id: "sub-run-live",
          parent_protocol_tool_call_id: "call-disp-2",
          subagent_profile_id: "prof-2",
          subagent_slug: "analyst",
          subagent_name: "分析助手",
          task_index: 2,
          task_summary: "交叉核对利润率",
          status: "running",
          error_code: null,
          created_at: "2026-11-16T00:00:01Z",
          first_started_at: "2026-11-16T00:00:02Z",
          finished_at: null,
          completed_tool_count: 1,
          total_tool_count: 3,
          active_tool_display_name: "查阅企业知识库",
          active_tool_count: 2,
          has_reasoning: false,
        },
        {
          sub_run_id: "sub-run-wait",
          parent_protocol_tool_call_id: "call-disp-3",
          subagent_profile_id: "prof-3",
          subagent_slug: "reviewer",
          subagent_name: "复核助手",
          task_index: 3,
          task_summary: "确认口径",
          status: "waiting_for_user_action",
          error_code: null,
          pending_interactions: [
            {
              id: "req-wait",
              type: "user_input",
              protocol_tool_call_id: null,
              tool_name: "request_user_input",
              approval_payload: null,
              input_payload: {
                input_request_id: "req-wait",
                question_message_id: "q-wait",
                question_text: "请确认是否含税？",
                options: [],
                allow_multiple: false,
                created_at: "2026-11-16T00:00:03Z",
              },
            },
          ],
          created_at: "2026-11-16T00:00:01Z",
          first_started_at: "2026-11-16T00:00:02Z",
          finished_at: null,
          completed_tool_count: 0,
          total_tool_count: 1,
          active_tool_display_name: null,
          active_tool_count: 0,
          has_reasoning: false,
        },
      ],
      pending_subagent_inputs: [
        {
          sub_run_id: "sub-run-other",
          subagent_slug: "other",
          subagent_name: "其他助手",
          task_index: 0,
          task_summary: "其他任务",
          input_request_id: "req-other",
          question_message_id: "q-other",
          question_text: "默认队首提问",
          created_at: "2026-11-16T00:00:02Z",
        },
        {
          sub_run_id: "sub-run-wait",
          subagent_slug: "reviewer",
          subagent_name: "复核助手",
          task_index: 3,
          task_summary: "确认口径",
          input_request_id: "req-wait",
          question_message_id: "q-wait",
          question_text: "请确认是否含税？",
          created_at: "2026-11-16T00:00:03Z",
        },
      ],
    });

    const fetchMock = vi.fn(
      async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = new URL(getRequestUrl(input), "http://localhost");
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_USER);
        }
        if (url.pathname === "/api/v1/projects") {
          return jsonResponse({ items: [PROJECT_A] });
        }
        if (url.pathname === "/api/v1/sessions") {
          return jsonResponse(listResponse([session], 1, 20, 1));
        }
        if (url.pathname === "/api/v1/sessions/session-1") {
          return jsonResponse(session);
        }
        if (url.pathname === "/api/v1/sessions/session-1/messages") {
          return jsonResponse({ items: [], next_before_sequence: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/files") {
          return jsonResponse({ items: [], next_cursor: null });
        }
        if (url.pathname === "/api/v1/skills") {
          return jsonResponse({ items: [] });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs") {
          return jsonResponse({ items: [parentRun], next_cursor: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/run-parent-1") {
          return jsonResponse(parentRun);
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/run-parent-1/tool-calls"
        ) {
          return jsonResponse({
            items: [
              {
                id: "rtcall-1",
                protocol_tool_call_id: "call-disp-1",
                ordinal: 1,
                round_no: 1,
                tool_id: "builtin_dispatch_subagents",
                tool_kind: "builtin",
                function_name: "dispatch_subagents",
                status: "completed",
                started_at: "2026-11-16T00:00:01Z",
                finished_at: "2026-11-16T00:00:06Z",
                duration_ms: 5000,
                error_code: null,
                truncated: false,
              },
              {
                id: "rtcall-2",
                protocol_tool_call_id: "call-disp-2",
                ordinal: 2,
                round_no: 1,
                tool_id: "builtin_dispatch_subagents",
                tool_kind: "builtin",
                function_name: "dispatch_subagents",
                status: "executing",
                started_at: "2026-11-16T00:00:01Z",
                finished_at: null,
                duration_ms: null,
                error_code: null,
                truncated: false,
              },
              {
                id: "rtcall-3",
                protocol_tool_call_id: "call-disp-3",
                ordinal: 3,
                round_no: 1,
                tool_id: "builtin_dispatch_subagents",
                tool_kind: "builtin",
                function_name: "dispatch_subagents",
                status: "executing",
                started_at: "2026-11-16T00:00:01Z",
                finished_at: null,
                duration_ms: null,
                error_code: null,
                truncated: false,
              },
            ],
            next_after_ordinal: null,
          });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/sub-run-done") {
          return jsonResponse(
            makeRun({
              id: "sub-run-done",
              status: "completed",
              has_reasoning: true,
              final_output_text: "2025 财报营收同比增长 18%。",
            }),
          );
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/sub-run-done/tool-calls"
        ) {
          return jsonResponse({ items: [], next_after_ordinal: null });
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/sub-run-done/reasoning"
        ) {
          return jsonResponse({
            items: [{ round_no: 1, text: "先核对年报摘要章节" }],
            next_after_round: null,
          });
        }
        if (url.pathname.endsWith("/stream") && method === "GET") {
          return createSseStreamResponse(url.pathname, init);
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      },
    );
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp("/chat/session-1");

    const progress = await screen.findByRole("region", { name: "执行进度" });
    // 已归组的 dispatch_subagents 不再重复渲染为普通工具行
    expect(within(progress).queryByText("协调协作助手")).toBeNull();
    expect(within(progress).getByText("1/3 已完成")).toBeInTheDocument();
    expect(
      within(progress).getByText(
        "正在调用「查阅企业知识库」等 2 个工具 · 已完成 1/3 步",
      ),
    ).toBeInTheDocument();

    // 点击已完成子任务在右侧边栏展示思考过程与最终执行结果摘要
    const expandButtons = within(progress).getAllByRole("button", {
      name: "查看详情",
    });
    await user.click(expandButtons[0]);
    const drawer = await screen.findByRole("dialog", {
      name: /协作任务详情/,
    });
    expect(
      await within(drawer).findByText("先核对年报摘要章节"),
    ).toBeInTheDocument();
    expect(
      await within(drawer).findByText("2025 财报营收同比增长 18%。"),
    ).toBeInTheDocument();

    // 关闭侧边栏后点击「前往补充」将停靠卡片定位到 #3 复核助手的待补充输入项
    await user.keyboard("{Escape}");
    await user.click(within(progress).getByRole("button", { name: "前往补充" }));
    const dock = await screen.findByRole("region", {
      name: "待处理交互",
    });
    expect(
      await within(dock).findByText("来自：#3 复核助手"),
    ).toBeInTheDocument();
    expect(within(dock).getByText("请确认是否含税？")).toBeInTheDocument();
  });

  it("终态折叠摘要去重已归组的 dispatch_subagents 步数", async () => {
    const session = makeSession({
      id: "session-1",
      project_id: PROJECT_A.id,
      title: "终态步数去重测试",
    });
    const parentRun = makeRun({
      status: "completed",
      finished_at: "2026-11-16T00:00:12Z",
      subagent_tasks: [
        {
          sub_run_id: "sub-run-1",
          parent_protocol_tool_call_id: "call-disp-1",
          subagent_profile_id: "prof-1",
          subagent_slug: "researcher",
          subagent_name: "调研助手",
          task_index: 1,
          task_summary: "检索行业报告",
          status: "completed",
          error_code: null,
          created_at: "2026-11-16T00:00:01Z",
          first_started_at: "2026-11-16T00:00:02Z",
          finished_at: "2026-11-16T00:00:06Z",
        },
        {
          sub_run_id: "sub-run-2",
          parent_protocol_tool_call_id: "call-disp-2",
          subagent_profile_id: "prof-2",
          subagent_slug: "analyst",
          subagent_name: "分析助手",
          task_index: 2,
          task_summary: "核对利润率",
          status: "completed",
          error_code: null,
          created_at: "2026-11-16T00:00:01Z",
          first_started_at: "2026-11-16T00:00:02Z",
          finished_at: "2026-11-16T00:00:08Z",
        },
      ],
    });

    const fetchMock = vi.fn(
      async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = new URL(getRequestUrl(input), "http://localhost");
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_USER);
        }
        if (url.pathname === "/api/v1/projects") {
          return jsonResponse({ items: [PROJECT_A] });
        }
        if (url.pathname === "/api/v1/sessions") {
          return jsonResponse(listResponse([session], 1, 20, 1));
        }
        if (url.pathname === "/api/v1/sessions/session-1") {
          return jsonResponse(session);
        }
        if (url.pathname === "/api/v1/sessions/session-1/messages") {
          return jsonResponse({ items: [], next_before_sequence: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/files") {
          return jsonResponse({ items: [], next_cursor: null });
        }
        if (url.pathname === "/api/v1/skills") {
          return jsonResponse({ items: [] });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs") {
          return jsonResponse({ items: [parentRun], next_cursor: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/run-parent-1") {
          return jsonResponse(parentRun);
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/run-parent-1/tool-calls"
        ) {
          return jsonResponse({
            items: [
              {
                id: "rtcall-kb",
                protocol_tool_call_id: "call-kb-1",
                ordinal: 1,
                round_no: 1,
                tool_id: "builtin_knowledge_search",
                tool_kind: "builtin",
                function_name: "knowledge_search",
                status: "completed",
                started_at: "2026-11-16T00:00:01Z",
                finished_at: "2026-11-16T00:00:02Z",
                duration_ms: 800,
                error_code: null,
                truncated: false,
              },
              {
                id: "rtcall-disp-1",
                protocol_tool_call_id: "call-disp-1",
                ordinal: 2,
                round_no: 2,
                tool_id: "builtin_dispatch_subagents",
                tool_kind: "builtin",
                function_name: "dispatch_subagents",
                status: "completed",
                started_at: "2026-11-16T00:00:02Z",
                finished_at: "2026-11-16T00:00:06Z",
                duration_ms: 4000,
                error_code: null,
                truncated: false,
              },
              {
                id: "rtcall-disp-2",
                protocol_tool_call_id: "call-disp-2",
                ordinal: 3,
                round_no: 2,
                tool_id: "builtin_dispatch_subagents",
                tool_kind: "builtin",
                function_name: "dispatch_subagents",
                status: "completed",
                started_at: "2026-11-16T00:00:02Z",
                finished_at: "2026-11-16T00:00:08Z",
                duration_ms: 6000,
                error_code: null,
                truncated: false,
              },
            ],
            next_after_ordinal: null,
          });
        }
        if (url.pathname.endsWith("/stream") && method === "GET") {
          return createSseStreamResponse(url.pathname, init);
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      },
    );
    vi.stubGlobal("fetch", fetchMock);

    renderApp("/chat/session-1");

    const progress = await screen.findByRole("region", { name: "执行进度" });
    // 1 个普通工具 + 2 个协作任务 = 3 个步骤，已归组的 2 个 dispatch_subagents 不重复计入
    expect(
      await within(progress).findByRole("button", {
        name: /已完成 3 个步骤 · 查阅企业知识库、2 个协作任务/,
      }),
    ).toBeInTheDocument();
  });

  it("待确认卡片点击「前往确认」滚动至审批区，且收到 subagent_status_changed 仅刷新已展开子任务", async () => {
    const session = makeSession({
      id: "session-1",
      project_id: PROJECT_A.id,
      title: "审批跳转与精准刷新测试",
    });
    const parentRun = makeRun({
      status: "waiting_for_subagents",
      subagent_tasks: [
        {
          sub_run_id: "sub-run-approval",
          parent_protocol_tool_call_id: "call-disp-a",
          subagent_profile_id: "prof-1",
          subagent_slug: "researcher",
          subagent_name: "调研助手",
          task_index: 1,
          task_summary: "写入汇总表",
          status: "waiting_for_user_action",
          error_code: null,
          created_at: "2026-11-16T00:00:01Z",
          first_started_at: "2026-11-16T00:00:02Z",
          finished_at: null,
        },
        {
          sub_run_id: "sub-run-live",
          parent_protocol_tool_call_id: "call-disp-b",
          subagent_profile_id: "prof-2",
          subagent_slug: "analyst",
          subagent_name: "分析助手",
          task_index: 2,
          task_summary: "检索补充材料",
          status: "running",
          error_code: null,
          created_at: "2026-11-16T00:00:01Z",
          first_started_at: "2026-11-16T00:00:02Z",
          finished_at: null,
          completed_tool_count: 0,
          total_tool_count: 1,
          active_tool_display_name: "查阅企业知识库",
          active_tool_count: 1,
          has_reasoning: true,
        },
      ],
      pending_subagent_approvals: [
        {
          sub_run_id: "sub-run-approval",
          subagent_slug: "researcher",
          subagent_name: "调研助手",
          task_index: 1,
          task_summary: "写入汇总表",
          call_id: "call-a",
          batch_message_id: "msg-a",
          ordinal: 1,
          function_name: "mcp_write_sheet",
          display_name: "写入表格",
          approval_summary: null,
          formatted_arguments: [],
          hidden_argument_count: 0,
          tool_kind: "mcp",
          approval_requested_at: "2026-11-16T00:00:03Z",
          safe_skill_projection: null,
        },
      ],
    });

    let liveDetailFetches = 0;
    let liveToolCallsFetches = 0;
    let liveReasoningFetches = 0;
    let unexpandedApprovalFetches = 0;

    const fetchMock = vi.fn(
      async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = new URL(getRequestUrl(input), "http://localhost");
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_USER);
        }
        if (url.pathname === "/api/v1/projects") {
          return jsonResponse({ items: [PROJECT_A] });
        }
        if (url.pathname === "/api/v1/sessions") {
          return jsonResponse(listResponse([session], 1, 20, 1));
        }
        if (url.pathname === "/api/v1/sessions/session-1") {
          return jsonResponse(session);
        }
        if (url.pathname === "/api/v1/sessions/session-1/messages") {
          return jsonResponse({ items: [], next_before_sequence: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/files") {
          return jsonResponse({ items: [], next_cursor: null });
        }
        if (url.pathname === "/api/v1/skills") {
          return jsonResponse({ items: [] });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs") {
          return jsonResponse({ items: [parentRun], next_cursor: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/run-parent-1") {
          return jsonResponse(parentRun);
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/run-parent-1/tool-calls"
        ) {
          return jsonResponse({ items: [], next_after_ordinal: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/sub-run-live") {
          liveDetailFetches += 1;
          return jsonResponse(
            makeRun({
              id: "sub-run-live",
              status: "running",
              has_reasoning: true,
            }),
          );
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/sub-run-live/tool-calls"
        ) {
          liveToolCallsFetches += 1;
          return jsonResponse({ items: [], next_after_ordinal: null });
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/sub-run-live/reasoning"
        ) {
          liveReasoningFetches += 1;
          return jsonResponse({ items: [], next_after_round: null });
        }
        if (url.pathname.includes("/runs/sub-run-approval")) {
          unexpandedApprovalFetches += 1;
          return jsonResponse(makeRun({ id: "sub-run-approval" }));
        }
        if (url.pathname.endsWith("/stream") && method === "GET") {
          return createSseStreamResponse(url.pathname, init);
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      },
    );
    vi.stubGlobal("fetch", fetchMock);
    const scrollIntoViewMock = vi.fn();
    const originalScrollIntoView = Element.prototype.scrollIntoView;
    Element.prototype.scrollIntoView = scrollIntoViewMock;

    try {
      const user = userEvent.setup();
      renderApp("/chat/session-1");

      const progress = await screen.findByRole("region", { name: "执行进度" });
      await screen.findByRole("region", { name: "待处理交互" });

      // 1. 点击「前往处理」平滑滚动到停靠交互卡片
      await user.click(
        within(progress).getByRole("button", { name: "前往处理" }),
      );
      expect(scrollIntoViewMock).toHaveBeenCalledWith({
        behavior: "smooth",
        block: "center",
      });

      // 2. 点击第二个子任务（sub-run-live）打开右侧边栏并按需建立单条子 Run SSE 流
      const expandButtons = within(progress).getAllByRole("button", {
        name: "查看详情",
      });
      await user.click(expandButtons[1]);
      const drawer = await screen.findByRole("dialog", {
        name: /协作任务详情/,
      });
      await waitFor(() => {
        expect(liveDetailFetches).toBeGreaterThanOrEqual(1);
        expect(liveToolCallsFetches).toBeGreaterThanOrEqual(1);
        expect(liveReasoningFetches).toBeGreaterThanOrEqual(1);
      });
      expect(unexpandedApprovalFetches).toBe(0);

      // 3. 在子 Run SSE 流上推送实时思考与实时输出增量，侧边栏即时流式渲染
      let subLiveStream: FakeSseStream | undefined;
      await waitFor(() => {
        subLiveStream = FakeSseStream.instances.find((item) =>
          item.url.endsWith("/runs/sub-run-live/stream"),
        );
        expect(subLiveStream).toBeDefined();
      });
      subLiveStream!.emit("snapshot", {
        execution_epoch: 1,
        payload: {
          status: "running",
          event_sequence: 1,
          events: [],
          events_complete: true,
          messages: [],
          messages_complete: true,
          snapshot_mode: "reset",
        },
        run_id: "sub-run-live",
      });
      subLiveStream!.emit("reasoning_delta", {
        execution_epoch: 1,
        payload: { delta_sequence: 1, round_no: 1, text: "正在核对利润表科目" },
        run_id: "sub-run-live",
      });
      subLiveStream!.emit("text_delta", {
        execution_epoch: 1,
        payload: { delta_sequence: 2, round_no: 1, text: "初步分析毛利率提升 2.4%" },
        run_id: "sub-run-live",
      });

      expect(
        await within(drawer).findByText("正在核对利润表科目"),
      ).toBeInTheDocument();
      expect(
        await within(drawer).findByText("初步分析毛利率提升 2.4%"),
      ).toBeInTheDocument();

      // 4. 在侧边栏头部切换到同轮 #1 调研助手，立即释放旧的 sub-run-live SSE 连接
      await user.click(
        within(drawer).getByRole("button", { name: /#1.*调研助手/ }),
      );
      await waitFor(() => {
        expect(subLiveStream?.closed).toBe(true);
      });
    } finally {
      Element.prototype.scrollIntoView = originalScrollIntoView;
    }
  });

  it("手动取消后父 Run 已 cancelled 而子任务仍在 cancelling 时，轮询收敛主卡片为已取消并停止计时", async () => {
    const session = makeSession({
      id: "session-1",
      project_id: PROJECT_A.id,
      title: "取消后子任务收敛测试",
    });
    let parentFetchCount = 0;
    const cancellingParentRun = makeRun({
      status: "cancelled",
      finished_at: "2026-11-16T00:00:10Z",
      subagent_tasks: [
        {
          sub_run_id: "sub-run-cancel-1",
          parent_protocol_tool_call_id: "call-disp-1",
          subagent_profile_id: "prof-1",
          subagent_slug: "payroll_auditor",
          subagent_name: "算薪前异常核查与差异归因助手",
          task_index: 1,
          task_summary: "核查薪档带宽合规",
          status: "cancelling",
          error_code: null,
          created_at: "2026-11-16T00:00:01Z",
          first_started_at: "2026-11-16T00:00:01.000Z",
          finished_at: null,
          completed_tool_count: 2,
          total_tool_count: 2,
          active_tool_display_name: null,
          active_tool_count: 0,
          has_reasoning: true,
        },
      ],
    });
    const settledParentRun = makeRun({
      status: "cancelled",
      finished_at: "2026-11-16T00:00:10Z",
      subagent_tasks: [
        {
          sub_run_id: "sub-run-cancel-1",
          parent_protocol_tool_call_id: "call-disp-1",
          subagent_profile_id: "prof-1",
          subagent_slug: "payroll_auditor",
          subagent_name: "算薪前异常核查与差异归因助手",
          task_index: 1,
          task_summary: "核查薪档带宽合规",
          status: "cancelled",
          error_code: "run_cancelled",
          created_at: "2026-11-16T00:00:01Z",
          first_started_at: "2026-11-16T00:00:01.000Z",
          finished_at: "2026-11-16T00:00:10.400Z",
          completed_tool_count: 2,
          total_tool_count: 2,
          active_tool_display_name: null,
          active_tool_count: 0,
          has_reasoning: true,
        },
      ],
    });

    const fetchMock = vi.fn(
      async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = new URL(getRequestUrl(input), "http://localhost");
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_USER);
        }
        if (url.pathname === "/api/v1/projects") {
          return jsonResponse({ items: [PROJECT_A] });
        }
        if (url.pathname === "/api/v1/sessions") {
          return jsonResponse(listResponse([session], 1, 20, 1));
        }
        if (url.pathname === "/api/v1/sessions/session-1") {
          return jsonResponse(session);
        }
        if (url.pathname === "/api/v1/sessions/session-1/messages") {
          return jsonResponse({ items: [], next_before_sequence: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/files") {
          return jsonResponse({ items: [], next_cursor: null });
        }
        if (url.pathname === "/api/v1/skills") {
          return jsonResponse({ items: [] });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs") {
          return jsonResponse({
            items: [parentFetchCount >= 2 ? settledParentRun : cancellingParentRun],
            next_cursor: null,
          });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/run-parent-1") {
          parentFetchCount += 1;
          return jsonResponse(
            parentFetchCount >= 2 ? settledParentRun : cancellingParentRun,
          );
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/run-parent-1/tool-calls"
        ) {
          return jsonResponse({ items: [], next_after_ordinal: null });
        }
        if (url.pathname.endsWith("/stream") && method === "GET") {
          return createSseStreamResponse(url.pathname, init);
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      },
    );
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp("/chat/session-1");

    const progress = await screen.findByRole("region", { name: "执行进度" });
    await user.click(
      await within(progress).findByRole("button", { name: /已执行 1 个步骤（已取消）/ }),
    );
    expect(await within(progress).findByText("正在停止")).toBeInTheDocument();
    expect(within(progress).getByText("1 停止中")).toBeInTheDocument();

    // 等待有界轮询触发，主卡片自动从「正在停止」收敛为「已取消」并显示精确耗时 9.4s
    await waitFor(
      () => {
        expect(within(progress).getByText("已取消")).toBeInTheDocument();
        expect(within(progress).getByText("9.4s")).toBeInTheDocument();
        expect(within(progress).queryByText("正在停止")).toBeNull();
      },
      { timeout: 4000 },
    );
  });

  it("打开子任务详情抽屉获取到最新 cancelled 状态时，立即同步主卡片状态与耗时", async () => {
    const session = makeSession({
      id: "session-1",
      project_id: PROJECT_A.id,
      title: "抽屉双向同步状态测试",
    });
    const staleParentRun = makeRun({
      status: "cancelled",
      finished_at: "2026-11-16T00:00:10Z",
      subagent_tasks: [
        {
          sub_run_id: "sub-run-sync-1",
          parent_protocol_tool_call_id: "call-disp-1",
          subagent_profile_id: "prof-1",
          subagent_slug: "payroll_auditor",
          subagent_name: "算薪前异常核查与差异归因助手",
          task_index: 1,
          task_summary: "核查薪档带宽合规",
          status: "cancelling",
          error_code: null,
          created_at: "2026-11-16T00:00:01Z",
          first_started_at: "2026-11-16T00:00:01.000Z",
          finished_at: null,
        },
      ],
    });
    const freshSubRun = makeRun({
      id: "sub-run-sync-1",
      parent_run_id: "run-parent-1",
      status: "cancelled",
      first_started_at: "2026-11-16T00:00:01.000Z",
      finished_at: "2026-11-16T00:00:10.400Z",
      error_code: null,
    });
    let parentDetailSynced = false;
    const syncedParentRun = makeRun({
      ...staleParentRun,
      subagent_tasks: [
        {
          ...staleParentRun.subagent_tasks![0],
          status: "cancelled",
          finished_at: "2026-11-16T00:00:10.400Z",
        },
      ],
    });

    const fetchMock = vi.fn(
      async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = new URL(getRequestUrl(input), "http://localhost");
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_USER);
        }
        if (url.pathname === "/api/v1/projects") {
          return jsonResponse({ items: [PROJECT_A] });
        }
        if (url.pathname === "/api/v1/sessions") {
          return jsonResponse(listResponse([session], 1, 20, 1));
        }
        if (url.pathname === "/api/v1/sessions/session-1") {
          return jsonResponse(session);
        }
        if (url.pathname === "/api/v1/sessions/session-1/messages") {
          return jsonResponse({ items: [], next_before_sequence: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/files") {
          return jsonResponse({ items: [], next_cursor: null });
        }
        if (url.pathname === "/api/v1/skills") {
          return jsonResponse({ items: [] });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs") {
          return jsonResponse({
            items: [parentDetailSynced ? syncedParentRun : staleParentRun],
            next_cursor: null,
          });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/run-parent-1") {
          return jsonResponse(
            parentDetailSynced ? syncedParentRun : staleParentRun,
          );
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/run-parent-1/tool-calls"
        ) {
          return jsonResponse({ items: [], next_after_ordinal: null });
        }
        if (url.pathname === "/api/v1/sessions/session-1/runs/sub-run-sync-1") {
          parentDetailSynced = true;
          return jsonResponse(freshSubRun);
        }
        if (
          url.pathname ===
          "/api/v1/sessions/session-1/runs/sub-run-sync-1/tool-calls"
        ) {
          return jsonResponse({ items: [], next_after_ordinal: null });
        }
        if (url.pathname.endsWith("/stream") && method === "GET") {
          return createSseStreamResponse(url.pathname, init);
        }
        throw new Error(`Unexpected request: ${method} ${url}`);
      },
    );
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp("/chat/session-1");

    const progress = await screen.findByRole("region", { name: "执行进度" });
    await user.click(
      await within(progress).findByRole("button", { name: /已执行 1 个步骤（已取消）/ }),
    );
    expect(await within(progress).findByText("正在停止")).toBeInTheDocument();

    // 点击「查看详情」后，抽屉拿到子 Run 的 cancelled 状态，主卡片必须立即同步为「已取消」与 9.4s
    await user.click(within(progress).getByRole("button", { name: "查看详情" }));

    const drawer = await screen.findByRole("dialog", { name: /协作任务详情/ });
    expect(await within(drawer).findByText("已取消")).toBeInTheDocument();
    expect(within(drawer).getByText("9.4s")).toBeInTheDocument();

    await waitFor(() => {
      expect(within(progress).getByText("已取消")).toBeInTheDocument();
      expect(within(progress).getByText("9.4s")).toBeInTheDocument();
      expect(within(progress).queryByText("正在停止")).toBeNull();
    });
  });
});
