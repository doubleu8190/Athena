import { act, renderHook } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import type {
  ConnectEventStreamOptions,
  EventStreamConnection,
} from "../../shared/api/sse";
import {
  INITIAL_RUN_STREAM_STATE,
  runStreamMode,
  runStreamReducer,
} from "./runStream";
import { useRunStream } from "./useRunStream";

describe("runStreamReducer 状态转移", () => {
  it("start 在相同 runId 下保留上下文，在切换 runId 时重置状态", () => {
    const running = {
      ...INITIAL_RUN_STREAM_STATE,
      connection: "open" as const,
      executionEpoch: 2,
      lastAppliedDeltaSeq: 5,
      notice: "旧提示",
      runId: "run_1",
      status: "running" as const,
      transientText: "旧内容",
    };

    const restartedSame = runStreamReducer(running, {
      runId: "run_1",
      status: null,
      type: "start",
    });
    expect(restartedSame.connection).toBe("connecting");
    expect(restartedSame.status).toBe("running");
    expect(restartedSame.executionEpoch).toBe(2);
    expect(restartedSame.lastAppliedDeltaSeq).toBe(5);
    expect(restartedSame.transientText).toBe("旧内容");

    const switched = runStreamReducer(running, {
      runId: "run_2",
      status: "queued",
      type: "start",
    });
    expect(switched).toEqual({
      ...INITIAL_RUN_STREAM_STATE,
      connection: "connecting",
      runId: "run_2",
      status: "queued",
    });
  });

  it("sync_status / query_terminal / settle_terminal / open / error / closed 正确收敛", () => {
    const synced = runStreamReducer(INITIAL_RUN_STREAM_STATE, {
      runId: "run_1",
      status: "running",
      type: "sync_status",
    });
    expect(synced.runId).toBe("run_1");
    expect(synced.status).toBe("running");

    const opened = runStreamReducer(synced, { type: "open" });
    expect(opened.connection).toBe("open");

    const errored = runStreamReducer(opened, { type: "error" });
    expect(errored.connection).toBe("error");
    expect(errored.notice).toContain("实时连接中断");

    const closed = runStreamReducer(errored, { type: "closed" });
    expect(closed.connection).toBe("closed");

    expect(
      runStreamReducer(closed, {
        runId: "other_run",
        status: "completed",
        type: "query_terminal",
      }),
    ).toBe(closed);

    const queriedTerminal = runStreamReducer(errored, {
      runId: "run_1",
      status: "failed",
      type: "query_terminal",
    });
    expect(queriedTerminal.connection).toBe("closed");
    expect(queriedTerminal.status).toBe("failed");

    const withText = {
      ...opened,
      notice: "警告",
      transientText: "临时文本",
    };
    expect(
      runStreamReducer(withText, {
        runId: "other_run",
        status: "completed",
        type: "settle_terminal",
      }),
    ).toBe(withText);

    const settled = runStreamReducer(withText, {
      runId: "run_1",
      status: "completed",
      type: "settle_terminal",
    });
    expect(settled.connection).toBe("closed");
    expect(settled.notice).toBeNull();
    expect(settled.status).toBe("completed");
    expect(settled.transientText).toBe("");
  });

  it("stream_resumed 在 epoch 推进时重置 lastAppliedDeltaSeq 与 transientText", () => {
    const epoch1State = {
      ...INITIAL_RUN_STREAM_STATE,
      connection: "error" as const,
      executionEpoch: 1,
      lastAppliedDeltaSeq: 10,
      notice: "中断提示",
      runId: "run_1",
      status: "running" as const,
      transientText: "第一代文本",
    };

    const sameEpoch = runStreamReducer(epoch1State, {
      epoch: 1,
      type: "stream_resumed",
    });
    expect(sameEpoch.connection).toBe("open");
    expect(sameEpoch.notice).toBeNull();
    expect(sameEpoch.lastAppliedDeltaSeq).toBe(10);
    expect(sameEpoch.transientText).toBe("第一代文本");

    const nextEpoch = runStreamReducer(epoch1State, {
      epoch: 2,
      status: "running",
      type: "stream_resumed",
    });
    expect(nextEpoch.connection).toBe("open");
    expect(nextEpoch.executionEpoch).toBe(2);
    expect(nextEpoch.lastAppliedDeltaSeq).toBe(0);
    expect(nextEpoch.transientText).toBe("");
    expect(nextEpoch.notice).toBeNull();
  });

  it("text_delta 按 epoch 与 deltaSequence 去重并忽略旧 epoch 或空文本", () => {
    const base = {
      ...INITIAL_RUN_STREAM_STATE,
      connection: "open" as const,
      executionEpoch: 2,
      runId: "run_1",
      status: "running" as const,
    };

    const first = runStreamReducer(base, {
      deltaSequence: 1,
      epoch: 2,
      text: "你好",
      type: "text_delta",
    });
    expect(first.transientText).toBe("你好");
    expect(first.lastAppliedDeltaSeq).toBe(1);

    // 重复与低序号被忽略
    expect(
      runStreamReducer(first, {
        deltaSequence: 1,
        epoch: 2,
        text: "重复",
        type: "text_delta",
      }),
    ).toBe(first);
    // 旧 epoch 被忽略
    expect(
      runStreamReducer(first, {
        deltaSequence: 2,
        epoch: 1,
        text: "旧代",
        type: "text_delta",
      }),
    ).toBe(first);
    // 空文本被忽略
    expect(
      runStreamReducer(first, {
        deltaSequence: 2,
        epoch: 2,
        text: "",
        type: "text_delta",
      }),
    ).toBe(first);

    const second = runStreamReducer(first, {
      deltaSequence: 2,
      epoch: 2,
      text: "世界",
      type: "text_delta",
    });
    expect(second.transientText).toBe("你好世界");
    expect(second.lastAppliedDeltaSeq).toBe(2);
  });

  it("graph_settled 忽略旧 epoch，同 epoch 终态保留文本，跨 epoch 清空文本", () => {
    const state = {
      ...INITIAL_RUN_STREAM_STATE,
      connection: "open" as const,
      executionEpoch: 2,
      notice: "提示",
      runId: "run_1",
      status: "running" as const,
      transientText: "已生成文本",
    };

    expect(
      runStreamReducer(state, {
        epoch: 1,
        status: "completed",
        type: "graph_settled",
      }),
    ).toBe(state);

    const sameEpochTerminal = runStreamReducer(state, {
      epoch: 2,
      status: "completed",
      type: "graph_settled",
    });
    expect(sameEpochTerminal.connection).toBe("closed");
    expect(sameEpochTerminal.notice).toBeNull();
    expect(sameEpochTerminal.status).toBe("completed");
    expect(sameEpochTerminal.transientText).toBe("已生成文本");

    const changedEpochTerminal = runStreamReducer(state, {
      epoch: 3,
      status: "completed",
      type: "graph_settled",
    });
    expect(changedEpochTerminal.executionEpoch).toBe(3);
    expect(changedEpochTerminal.transientText).toBe("");

    const waitingState = runStreamReducer(state, {
      epoch: 2,
      status: "waiting_for_user_action",
      type: "graph_settled",
    });
    expect(waitingState.transientText).toBe("");
  });

  it("runStreamMode 映射各 Run 状态", () => {
    expect(runStreamMode("queued")).toBe("live");
    expect(runStreamMode("running")).toBe("live");
    expect(runStreamMode("cancelling")).toBe("live");
    expect(runStreamMode("waiting_for_user_action")).toBe("waiting");
    expect(runStreamMode("completed")).toBeNull();
    expect(runStreamMode(null)).toBeNull();
  });
});

describe("useRunStream 核心流式行为", () => {
  const originalRequestAnimationFrame = globalThis.requestAnimationFrame;
  const originalCancelAnimationFrame = globalThis.cancelAnimationFrame;

  beforeEach(() => {
    vi.stubGlobal("requestAnimationFrame", (callback: FrameRequestCallback) => {
      callback(0);
      return 1;
    });
    vi.stubGlobal("cancelAnimationFrame", vi.fn());
  });

  afterEach(() => {
    globalThis.requestAnimationFrame = originalRequestAnimationFrame;
    globalThis.cancelAnimationFrame = originalCancelAnimationFrame;
  });

  function createConnectorHarness() {
    const connections: Array<{
      closed: boolean;
      confirmed: Array<string | null>;
      onEvent: ConnectEventStreamOptions["onEvent"];
      onOpen?: ConnectEventStreamOptions["onOpen"];
      onError?: ConnectEventStreamOptions["onError"];
      url: string;
    }> = [];

    const streamConnector = (
      url: string,
      options: ConnectEventStreamOptions,
    ): EventStreamConnection => {
      const entry = {
        closed: false,
        confirmed: [] as Array<string | null>,
        onError: options.onError,
        onEvent: options.onEvent,
        onOpen: options.onOpen,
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

    return { connections, streamConnector };
  }

  it("跨 Run 切换后重置 lastAppliedDeltaSeqRef，新 Run 低序号 text_delta 不被丢弃", () => {
    const { connections, streamConnector } = createConnectorHarness();
    const { rerender, result } = renderHook(
      ({ runId }: { runId: string }) =>
        useRunStream({
          enabled: true,
          onReconcile: vi.fn(),
          runId,
          sessionId: "sess_1",
          status: "running",
          streamConnector,
        }),
      { initialProps: { runId: "run_1" } },
    );

    const conn1 = connections[0];
    act(() => {
      conn1.onOpen?.();
      conn1.onEvent({
        data: JSON.stringify({
          execution_epoch: 1,
          mode: "messages",
          payload: { delta_sequence: 3, text: "旧回复" },
          run_id: "run_1",
        }),
        event: "text_delta",
        id: "1-0",
      });
    });
    expect(result.current.state.transientText).toBe("旧回复");

    rerender({ runId: "run_2" });
    const conn2 = connections[1];
    act(() => {
      conn2.onOpen?.();
      conn2.onEvent({
        data: JSON.stringify({
          execution_epoch: 1,
          mode: "messages",
          payload: { delta_sequence: 1, text: "新回复首段" },
          run_id: "run_2",
        }),
        event: "text_delta",
        id: "2-0",
      });
    });
    expect(result.current.state.transientText).toBe("新回复首段");
    expect(conn1.closed).toBe(true);
  });

  it("跨 epoch 推进后清理旧序号状态并正确渲染低序号文本增量", () => {
    const { connections, streamConnector } = createConnectorHarness();
    const { result } = renderHook(() =>
      useRunStream({
        enabled: true,
        onReconcile: vi.fn(),
        runId: "run_epoch",
        sessionId: "sess_epoch",
        status: "running",
        streamConnector,
      }),
    );

    const conn = connections[0];
    act(() => {
      conn.onOpen?.();
      conn.onEvent({
        data: JSON.stringify({
          execution_epoch: 1,
          mode: "messages",
          payload: { delta_sequence: 5, text: "代次一" },
          run_id: "run_epoch",
        }),
        event: "text_delta",
        id: "10-0",
      });
    });
    expect(result.current.state.transientText).toBe("代次一");

    act(() => {
      conn.onEvent({
        data: JSON.stringify({
          execution_epoch: 2,
          mode: "messages",
          payload: { delta_sequence: 1, text: "代次二" },
          run_id: "run_epoch",
        }),
        event: "text_delta",
        id: "11-0",
      });
    });
    expect(result.current.state.transientText).toBe("代次二");
    expect(result.current.state.executionEpoch).toBe(2);
  });

  it("终态 run_completed 确认游标、关闭连接并触发收敛", () => {
    const { connections, streamConnector } = createConnectorHarness();
    const onReconcile = vi.fn();
    const { result } = renderHook(() =>
      useRunStream({
        enabled: true,
        onReconcile,
        runId: "run_done",
        sessionId: "sess_done",
        status: "running",
        streamConnector,
      }),
    );

    const conn = connections[0];
    act(() => {
      conn.onOpen?.();
      conn.onEvent({
        data: JSON.stringify({
          execution_epoch: 1,
          mode: "updates",
          run_id: "run_done",
        }),
        event: "run_completed",
        id: "99-0",
      });
    });

    expect(conn.confirmed).toContain("99-0");
    expect(conn.closed).toBe(true);
    expect(result.current.state.connection).toBe("closed");
    expect(result.current.state.status).toBe("completed");
    expect(onReconcile).toHaveBeenCalled();
  });
});
