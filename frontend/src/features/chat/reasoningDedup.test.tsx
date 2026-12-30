import { act, fireEvent, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import {
  FakeSseStream,
  createSseStreamResponse,
} from "../../test/fakeSseStream";
import {
  getRequestUrl,
  listResponse,
  makeMessage,
  makeRun,
  makeSession,
  PROJECT_A,
  TEST_USER,
} from "../../test/fixtures";
import { jsonResponse, renderApp } from "../../test/testUtils";

afterEach(() => {
  FakeSseStream.instances = [];
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

function setupChatFetchMock(options: {
  sessionId: string;
  runId: string;
  title: string;
  reasoningItems?: Array<{ round_no: number; text: string; status: string }>;
}) {
  const { sessionId, runId, title, reasoningItems } = options;
  const session = makeSession({
    id: sessionId,
    project_id: PROJECT_A.id,
    title,
  });
  let currentRun = makeRun({
    id: runId,
    session_id: sessionId,
    status: "running",
  });
  let currentMessages = [
    makeMessage({
      id: `msg-user-${runId}`,
      parts: [{ text: "请给出评审结论", type: "text" }],
      role: "user",
      run_id: runId,
      sequence: 1,
      session_id: sessionId,
    }),
  ];

  vi.stubGlobal(
    "fetch",
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(getRequestUrl(input), "http://localhost");
      if (url.pathname.endsWith("/auth/me")) {
        return jsonResponse(TEST_USER);
      }
      if (url.pathname === "/api/v1/models") {
        return jsonResponse({ default_model_id: null, items: [] });
      }
      if (url.pathname === "/api/v1/knowledge-bases") {
        return jsonResponse({ items: [], page: 1, page_size: 100 });
      }
      if (url.pathname === "/api/v1/skills") {
        return jsonResponse({ items: [] });
      }
      if (url.pathname === "/api/v1/projects") {
        return jsonResponse(listResponse([PROJECT_A], 1, 100, 1));
      }
      if (url.pathname === "/api/v1/sessions") {
        return jsonResponse(listResponse([session], 1, 30, 1));
      }
      if (url.pathname === `/api/v1/sessions/${sessionId}`) {
        return jsonResponse(session);
      }
      if (url.pathname === `/api/v1/sessions/${sessionId}/messages`) {
        return jsonResponse({
          items: currentMessages,
          next_before_sequence: null,
        });
      }
      if (url.pathname === `/api/v1/sessions/${sessionId}/files`) {
        return jsonResponse({ items: [], next_after_file_id: null });
      }
      if (url.pathname === `/api/v1/sessions/${sessionId}/runs`) {
        return jsonResponse({ items: [currentRun], next_cursor: null });
      }
      if (url.pathname === `/api/v1/sessions/${sessionId}/runs/${runId}`) {
        return jsonResponse(currentRun);
      }
      if (
        url.pathname ===
        `/api/v1/sessions/${sessionId}/runs/${runId}/tool-calls`
      ) {
        return jsonResponse({ items: [], next_after_ordinal: null });
      }
      if (
        url.pathname ===
        `/api/v1/sessions/${sessionId}/runs/${runId}/reasoning`
      ) {
        return jsonResponse({
          items: reasoningItems ?? [
            {
              round_no: 1,
              text: "先核对输入约束。",
              status: "completed",
            },
          ],
          next_after_round: null,
        });
      }
      if (
        url.pathname === `/api/v1/sessions/${sessionId}/runs/${runId}/stream`
      ) {
        return createSseStreamResponse(url.pathname, init);
      }
      if (url.pathname.includes("/threads") || url.pathname.includes("/branches")) {
        return jsonResponse({ items: [] });
      }
      return jsonResponse({});
    }),
  );

  return {
    completeRunWithReasoning() {
      currentRun = makeRun({
        id: runId,
        session_id: sessionId,
        status: "completed",
      });
      currentMessages = [
        ...currentMessages,
        makeMessage({
          has_reasoning: true,
          id: `msg-assistant-${runId}`,
          parts: [{ text: "最终评审结论如下。", type: "text" }],
          role: "assistant",
          run_id: runId,
          sequence: 2,
          session_id: sessionId,
        }),
      ];
    },
  };
}

describe("思考过程去重渲染集成测试", () => {
  it("标准对话完成且推送内置节点事件时，仅渲染 1 个思考过程且不展示内部节点", async () => {
    const mock = setupChatFetchMock({
      runId: "run-std-dedup",
      sessionId: "session-std-dedup",
      title: "标准对话思考去重",
    });

    renderApp("/chat/session-std-dedup");

    await waitFor(() => {
      expect(FakeSseStream.instances).toHaveLength(1);
    });
    const source = FakeSseStream.instances[0];

    act(() => {
      for (const [index, nodeId] of [
        "ingest_input",
        "compact_context",
        "llm_node",
      ].entries()) {
        source.emit("node_completed", {
          execution_epoch: 1,
          mode: "updates",
          node_id: nodeId,
          payload: { status: "SUCCEEDED" },
          run_id: "run-std-dedup",
          seq: index + 1,
        });
      }
      source.emit("reasoning_delta", {
        execution_epoch: 1,
        payload: { delta_sequence: 1, round_no: 1, text: "先核对输入约束。" },
        run_id: "run-std-dedup",
      });
    });

    mock.completeRunWithReasoning();
    act(() => {
      source.emit("run_completed", {
        execution_epoch: 1,
        mode: "updates",
        payload: { status: "completed" },
        run_id: "run-std-dedup",
        seq: 4,
      });
    });

    await waitFor(() => {
      expect(screen.getByText("最终评审结论如下。")).toBeInTheDocument();
    });

    await waitFor(() => {
      expect(screen.getAllByText("思考过程")).toHaveLength(1);
    });
    expect(screen.queryByText("ingest_input")).not.toBeInTheDocument();
    expect(screen.queryByText("compact_context")).not.toBeInTheDocument();
    expect(screen.queryByText("llm_node")).not.toBeInTheDocument();
    expect(screen.queryByLabelText("工作流节点进度")).not.toBeInTheDocument();
  });

  it("自定义工作流完成且无工具调用但有思考过程时，仅在进度条渲染 1 个思考过程", async () => {
    const mock = setupChatFetchMock({
      runId: "run-wf-dedup",
      sessionId: "session-wf-dedup",
      title: "自定义工作流思考去重",
    });

    renderApp("/chat/session-wf-dedup");

    await waitFor(() => {
      expect(FakeSseStream.instances).toHaveLength(1);
    });
    const source = FakeSseStream.instances[0];

    act(() => {
      source.emit("node_completed", {
        execution_epoch: 1,
        mode: "updates",
        node_id: "planner",
        payload: { status: "SUCCEEDED" },
        run_id: "run-wf-dedup",
        seq: 1,
      });
      source.emit("node_completed", {
        execution_epoch: 1,
        mode: "updates",
        node_id: "finalize",
        payload: { status: "SUCCEEDED" },
        run_id: "run-wf-dedup",
        seq: 2,
      });
      source.emit("reasoning_delta", {
        execution_epoch: 1,
        payload: { delta_sequence: 1, round_no: 1, text: "先核对输入约束。" },
        run_id: "run-wf-dedup",
      });
    });

    mock.completeRunWithReasoning();
    act(() => {
      source.emit("run_completed", {
        execution_epoch: 1,
        mode: "updates",
        payload: { status: "completed" },
        run_id: "run-wf-dedup",
        seq: 3,
      });
    });

    await waitFor(() => {
      expect(screen.getByText("最终评审结论如下。")).toBeInTheDocument();
    });

    await waitFor(() => {
      expect(screen.getByLabelText("工作流节点进度")).toBeInTheDocument();
    });
    expect(screen.getByText("planner")).toBeInTheDocument();
    expect(screen.getByText("finalize")).toBeInTheDocument();
    expect(screen.getAllByText("思考过程")).toHaveLength(1);
  });

  it("流式高 superstep 映射为 Run 内连续轮次号，完成态展开不显示第 29 轮", async () => {
    const mock = setupChatFetchMock({
      reasoningItems: [
        {
          round_no: 29,
          text: "历史接口返回高轮次号时仍按顺序展示。",
          status: "completed",
        },
      ],
      runId: "run-round-index",
      sessionId: "session-round-index",
      title: "思考轮次编号回归",
    });

    renderApp("/chat/session-round-index");

    await waitFor(() => {
      expect(FakeSseStream.instances).toHaveLength(1);
    });
    const source = FakeSseStream.instances[0];

    act(() => {
      source.emit("stream_resumed", {
        execution_epoch: 1,
        mode: "updates",
        payload: { status: "running" },
        run_id: "run-round-index",
        seq: 1,
      });
      source.emit("reasoning_delta", {
        execution_epoch: 1,
        payload: { text: "第一段思考" },
        run_id: "run-round-index",
        superstep: 29,
      });
      source.emit("reasoning_delta", {
        execution_epoch: 1,
        payload: { text: "第二段思考" },
        run_id: "run-round-index",
        superstep: 32,
      });
    });

    await waitFor(() => {
      expect(screen.getByText("第一段思考")).toBeInTheDocument();
      expect(screen.getByText("第二段思考")).toBeInTheDocument();
    });
    expect(screen.getByText("第 1 轮")).toBeInTheDocument();
    expect(screen.getByText("第 2 轮")).toBeInTheDocument();
    expect(screen.queryByText("第 29 轮")).not.toBeInTheDocument();
    expect(screen.queryByText("第 30 轮")).not.toBeInTheDocument();
    expect(screen.queryByText("第 33 轮")).not.toBeInTheDocument();

    mock.completeRunWithReasoning();
    act(() => {
      source.emit("run_completed", {
        execution_epoch: 1,
        mode: "updates",
        payload: { status: "completed" },
        run_id: "run-round-index",
        seq: 2,
      });
    });

    await waitFor(() => {
      expect(screen.getByText("最终评审结论如下。")).toBeInTheDocument();
    });
    fireEvent.click(screen.getByRole("button", { name: "思考过程" }));

    await waitFor(() => {
      expect(
        screen.getByText("历史接口返回高轮次号时仍按顺序展示。"),
      ).toBeInTheDocument();
    });
    expect(screen.getByText("第 1 轮")).toBeInTheDocument();
    expect(screen.queryByText("第 29 轮")).not.toBeInTheDocument();
  });
});
