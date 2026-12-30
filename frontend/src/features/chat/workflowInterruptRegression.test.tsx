import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { act, fireEvent, render, renderHook, screen, waitFor } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";

import {
  formatPlanPayloadForSchema,
  parsePlanSteps,
  SessionInterruptOverlayDock,
} from "./SessionGraphControls";
import { getRun, submitRunInterruptDecision } from "./api";
import { appendStreamCursorParam, useRunStream } from "./useRunStream";
import type {
  ConnectEventStreamOptions,
  EventStreamConnection,
} from "../../shared/api/sse";

vi.mock("./api", async (importOriginal) => {
  const actual = await importOriginal<typeof import("./api")>();
  return {
    ...actual,
    getRun: vi.fn(),
    submitRunInterruptDecision: vi.fn(),
  };
});

describe("D1 regression: SSE cursor resume and epoch guard", () => {
  it("appendStreamCursorParam adds or replaces after_cursor cleanly", () => {
    expect(appendStreamCursorParam("/api/v1/sessions/s1/runs/r1/stream", "100-0")).toBe(
      "/api/v1/sessions/s1/runs/r1/stream?after_cursor=100-0",
    );
    expect(
      appendStreamCursorParam("/api/v1/sessions/s1/runs/r1/stream?modes=updates", "200-1"),
    ).toBe("/api/v1/sessions/s1/runs/r1/stream?modes=updates&after_cursor=200-1");
  });

  it("ignores replayed waiting event from earlier epoch and advances to epoch 2 completion", () => {
    const connections: Array<{
      closed: boolean;
      confirmed: Array<string | null>;
      onEvent: ConnectEventStreamOptions["onEvent"];
      url: string;
    }> = [];

    const streamConnector = (
      url: string,
      options: ConnectEventStreamOptions,
    ): EventStreamConnection => {
      const entry = {
        closed: false,
        confirmed: [] as Array<string | null>,
        onEvent: options.onEvent,
        url,
      };
      connections.push(entry);
      return {
        close: () => {
          entry.closed = true;
        },
        get closed() {
          return entry.closed;
        },
        confirmEventId: (id) => {
          entry.confirmed.push(id);
        },
      };
    };

    const { rerender, result } = renderHook(
      ({ status }: { status: "running" | "waiting_for_user_action" }) =>
        useRunStream({
          enabled: true,
          onReconcile: vi.fn(),
          runId: "run_d1",
          sessionId: "sess_d1",
          status,
          streamConnector,
        }),
      { initialProps: { status: "running" } },
    );

    expect(connections).toHaveLength(1);
    const conn1 = connections[0];

    act(() => {
      conn1.onEvent({
        data: JSON.stringify({
          execution_epoch: 1,
          mode: "updates",
          node_id: "start",
          payload: { status: "SUCCEEDED" },
          run_id: "run_d1",
          seq: 1,
        }),
        event: "node_completed",
        id: "1-0",
      });
      conn1.onEvent({
        data: JSON.stringify({
          execution_epoch: 1,
          mode: "updates",
          node_id: "review_gate",
          payload: { status: "INTERRUPTED" },
          run_id: "run_d1",
          seq: 2,
        }),
        event: "node_interrupted",
        id: "2-0",
      });
      conn1.onEvent({
        data: JSON.stringify({
          execution_epoch: 1,
          mode: "updates",
          payload: { status: "waiting_for_user_action" },
          run_id: "run_d1",
          seq: 3,
        }),
        event: "run_waiting_for_user_action",
        id: "3-0",
      });
    });

    expect(conn1.closed).toBe(true);
    expect(result.current.state.workflowNodeSteps).toEqual([
      { durationMs: undefined, errorCode: undefined, nodeId: "start", status: "completed" },
      {
        durationMs: undefined,
        errorCode: undefined,
        nodeId: "review_gate",
        status: "interrupted",
      },
    ]);

    rerender({ status: "waiting_for_user_action" });
    rerender({ status: "running" });

    expect(connections).toHaveLength(2);
    const conn2 = connections[1];
    expect(conn2.url).toContain("after_cursor=3-0");

    // 即使后端重放第 1 代 waiting 事件，前端也不应关流或触发重连风暴。
    act(() => {
      conn2.onEvent({
        data: JSON.stringify({
          execution_epoch: 1,
          mode: "updates",
          payload: { status: "waiting_for_user_action" },
          run_id: "run_d1",
          seq: 3,
        }),
        event: "run_waiting_for_user_action",
        id: "3-0",
      });
    });
    expect(conn2.closed).toBe(false);
    expect(connections).toHaveLength(2);

    act(() => {
      conn2.onEvent({
        data: JSON.stringify({
          execution_epoch: 2,
          mode: "updates",
          node_id: "review_gate",
          payload: { status: "SUCCEEDED" },
          run_id: "run_d1",
          seq: 4,
        }),
        event: "node_completed",
        id: "4-0",
      });
      conn2.onEvent({
        data: JSON.stringify({
          execution_epoch: 2,
          mode: "updates",
          node_id: "finalize",
          payload: { status: "SUCCEEDED" },
          run_id: "run_d1",
          seq: 5,
        }),
        event: "node_completed",
        id: "5-0",
      });
      conn2.onEvent({
        data: JSON.stringify({
          execution_epoch: 2,
          mode: "updates",
          payload: { status: "completed" },
          run_id: "run_d1",
          seq: 6,
        }),
        event: "run_completed",
        id: "6-0",
      });
    });

    expect(connections).toHaveLength(2);
    expect(conn2.closed).toBe(true);
    expect(result.current.state.status).toBe("completed");
    expect(result.current.state.workflowNodeSteps).toEqual([
      { durationMs: undefined, errorCode: undefined, nodeId: "start", status: "completed" },
      { durationMs: undefined, errorCode: undefined, nodeId: "review_gate", status: "completed" },
      { durationMs: undefined, errorCode: undefined, nodeId: "finalize", status: "completed" },
    ]);
  });
});

describe("D2 regression: PLAN_REVIEW string plan parsing and single dock ownership", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("parses string plan from payload or state_snapshot and formats per editable schema", () => {
    const stepsFromTop = parsePlanSteps({
      plan: "1. 收集日志\n2. 定位根因\n- 验证修复",
    });
    expect(stepsFromTop.map((s) => s.title)).toEqual(["收集日志", "定位根因", "验证修复"]);

    const stepsFromSnapshot = parsePlanSteps({
      state_snapshot: { plan: "第一步\n第二步" },
    });
    expect(stepsFromSnapshot.map((s) => s.title)).toEqual(["第一步", "第二步"]);

    const formattedString = formatPlanPayloadForSchema(stepsFromTop, {
      properties: { plan: { type: "string" } },
      type: "object",
    });
    expect(formattedString).toBe("1. 收集日志\n2. 定位根因\n3. 验证修复");

    const formattedArray = formatPlanPayloadForSchema(stepsFromTop, {
      properties: { plan: { type: "array" } },
      type: "object",
    });
    expect(Array.isArray(formattedArray)).toBe(true);
  });

  it("SessionInterruptOverlayDock enables confirm for string plan and reports owned ticket ids", async () => {
    vi.mocked(getRun).mockResolvedValue({
      pending_interactions: [
        {
          editable_schema: {
            properties: { plan: { type: "string" } },
            type: "object",
          },
          id: "tkt_plan_1",
          interrupt_type: "PLAN_REVIEW",
          payload: {
            state_snapshot: { plan: "1. 检查配置\n2. 重启服务" },
            title: "执行计划审阅",
          },
          type: "tool_approval",
        },
      ],
    } as never);
    vi.mocked(submitRunInterruptDecision).mockResolvedValue({} as never);

    const onActionableTicketIdsChange = vi.fn();
    const queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    });

    render(
      <QueryClientProvider client={queryClient}>
        <SessionInterruptOverlayDock
          onActionableTicketIdsChange={onActionableTicketIdsChange}
          runId="run_plan_1"
          sessionId="sess_plan_1"
          waiting
        />
      </QueryClientProvider>,
    );

    const confirmBtn = await screen.findByRole("button", { name: "确认并执行" });
    expect(confirmBtn).toBeEnabled();
    expect(screen.getByDisplayValue("检查配置")).toBeInTheDocument();
    expect(screen.getByDisplayValue("重启服务")).toBeInTheDocument();

    await waitFor(() => {
      expect(onActionableTicketIdsChange).toHaveBeenCalledWith(["tkt_plan_1"]);
    });

    fireEvent.click(confirmBtn);
    await waitFor(() => {
      expect(submitRunInterruptDecision).toHaveBeenCalledWith(
        "sess_plan_1",
        "run_plan_1",
        "tkt_plan_1",
        {
          action: "EDIT_APPROVE",
          edited_payload: { plan: "1. 检查配置\n2. 重启服务" },
        },
      );
    });
  });

  it("SessionInterruptOverlayDock handles TOOL_APPROVAL edit-approve with script hash and reject", async () => {
    vi.mocked(getRun).mockResolvedValue({
      pending_interactions: [
        {
          editable_schema: {
            properties: {
              amount: { title: "金额", type: "number" },
            },
            type: "object",
          },
          id: "tkt_tool_1",
          interrupt_type: "TOOL_APPROVAL",
          payload: {
            function_name: "transfer_funds",
            proposed_arguments: { amount: 100 },
            script_sha256: "sha256_deadbeef",
          },
          type: "tool_approval",
        },
      ],
    } as never);
    vi.mocked(submitRunInterruptDecision).mockResolvedValue({} as never);

    const queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    });

    render(
      <QueryClientProvider client={queryClient}>
        <SessionInterruptOverlayDock
          runId="run_tool_1"
          sessionId="sess_tool_1"
          waiting
        />
      </QueryClientProvider>,
    );

    const amountInput = await screen.findByDisplayValue("100");
    fireEvent.change(amountInput, { target: { value: "250" } });
    fireEvent.click(screen.getByRole("button", { name: "修改并批准" }));

    await waitFor(() => {
      expect(submitRunInterruptDecision).toHaveBeenCalledWith(
        "sess_tool_1",
        "run_tool_1",
        "tkt_tool_1",
        {
          action: "EDIT_APPROVE",
          edited_payload: { amount: 250 },
          expected_script_sha256: "sha256_deadbeef",
        },
      );
    });

    fireEvent.click(screen.getByRole("button", { name: "拒绝" }));
    await waitFor(() => {
      expect(submitRunInterruptDecision).toHaveBeenCalledWith(
        "sess_tool_1",
        "run_tool_1",
        "tkt_tool_1",
        { action: "REJECT" },
      );
    });
  });

  it("SessionInterruptOverlayDock surfaces load errors and supports retry", async () => {
    vi.mocked(getRun)
      .mockRejectedValueOnce(new Error("网络异常"))
      .mockResolvedValueOnce({ pending_interactions: [] } as never);

    const queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    });

    render(
      <QueryClientProvider client={queryClient}>
        <SessionInterruptOverlayDock
          runId="run_err_1"
          sessionId="sess_err_1"
          waiting
        />
      </QueryClientProvider>,
    );

    expect(await screen.findByText("网络异常")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "重试" }));
    await waitFor(() => {
      expect(getRun).toHaveBeenCalledTimes(2);
    });
  });
});
