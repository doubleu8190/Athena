import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { act, renderHook } from "@testing-library/react";
import type { ReactNode } from "react";
import { MemoryRouter } from "react-router-dom";
import { afterEach, describe, expect, it, vi } from "vitest";

import { getRequestUrl, makeRun } from "../../test/fixtures";
import { jsonResponse } from "../../test/testUtils";
import { DraftChatProvider } from "./DraftChatContext";
import type { Run } from "./model";
import {
  useSessionChatCommands,
  type RunSnapshotRefValue,
  type UseSessionChatCommandsOptions,
} from "./useSessionChatCommands";

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, reject, resolve };
}

function createWrapper(queryClient: QueryClient) {
  return function Wrapper({ children }: { children: ReactNode }) {
    return (
      <MemoryRouter initialEntries={["/chat/session-cmd"]}>
        <QueryClientProvider client={queryClient}>
          <DraftChatProvider>{children}</DraftChatProvider>
        </QueryClientProvider>
      </MemoryRouter>
    );
  };
}

function createOptions(
  overrides: Partial<UseSessionChatCommandsOptions> = {},
): UseSessionChatCommandsOptions {
  const runSnapshotRef: { current: RunSnapshotRefValue } = {
    current: {
      run: overrides.run ?? null,
      status: overrides.status ?? null,
      streamRunId: null,
      streamStatus: null,
    },
  };
  return {
    flushReconcile: vi.fn(),
    hasPendingInteractions: false,
    isActive: false,
    isLatestRun: true,
    latestRunsIsSuccess: true,
    run: null,
    runSnapshotRef,
    sessionId: "session-cmd",
    setSelectedRunId: vi.fn(),
    status: null,
    syncStreamStatus: vi.fn(),
    ...overrides,
  };
}

describe("useSessionChatCommands 命令与审批子 Hook", () => {
  it("普通提交 503 失败后相同指纹复用 request_id，变更知识库三态或 4xx 后签发新键", async () => {
    const queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    });
    const submittedBodies: Array<Record<string, unknown>> = [];
    let attempt = 0;
    vi.stubGlobal(
      "fetch",
      vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
        attempt += 1;
        submittedBodies.push(
          JSON.parse(String(init?.body ?? "{}")) as Record<string, unknown>,
        );
        if (attempt === 1) {
          return jsonResponse({ detail: "temporary_unavailable" }, 503);
        }
        if (attempt === 2) {
          return jsonResponse({ detail: "request_id_conflict" }, 409);
        }
        return jsonResponse(
          makeRun({
            id: "run-submitted",
            session_id: "session-cmd",
            status: "queued",
          }),
        );
      }),
    );

    const options = createOptions();
    const { result } = renderHook(() => useSessionChatCommands(options), {
      wrapper: createWrapper(queryClient),
    });

    // 1. 首次提交命中 503（可复用 request_id）
    let firstOk = true;
    await act(async () => {
      firstOk = await result.current.handleSubmit("汇总华东区 Q4 营收");
    });
    expect(firstOk).toBe(false);
    expect(result.current.commandError).toBeTruthy();

    // 2. 相同参数重试 -> 复用相同 request_id，本次命中 409（不可复用）
    await act(async () => {
      await result.current.handleSubmit("汇总华东区 Q4 营收");
    });
    expect(submittedBodies[1]?.request_id).toBe(submittedBodies[0]?.request_id);

    // 3. 4xx 后再次重试 -> 即使参数相同也签发全新 request_id 并成功提交
    let thirdOk = false;
    await act(async () => {
      thirdOk = await result.current.handleSubmit("汇总华东区 Q4 营收");
    });
    expect(thirdOk).toBe(true);
    expect(submittedBodies[2]?.request_id).not.toBe(
      submittedBodies[1]?.request_id,
    );
    expect(options.setSelectedRunId).toHaveBeenCalledWith("run-submitted");
    expect(options.syncStreamStatus).toHaveBeenCalledWith(
      "run-submitted",
      "queued",
    );
  });

  it("提交 503 后仅切换知识库三态（null -> []）即判定指纹变更并换新 request_id", async () => {
    const queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    });
    const submittedBodies: Array<Record<string, unknown>> = [];
    let attempt = 0;
    vi.stubGlobal(
      "fetch",
      vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
        attempt += 1;
        submittedBodies.push(
          JSON.parse(String(init?.body ?? "{}")) as Record<string, unknown>,
        );
        if (attempt === 1) {
          return jsonResponse({ detail: "temporary_unavailable" }, 503);
        }
        return jsonResponse(
          makeRun({
            id: "run-kb-changed",
            session_id: "session-cmd",
            status: "queued",
          }),
        );
      }),
    );

    const options = createOptions();
    const { result } = renderHook(() => useSessionChatCommands(options), {
      wrapper: createWrapper(queryClient),
    });

    await act(async () => {
      await result.current.handleSubmit("分析费用结构");
    });
    act(() => {
      result.current.setKnowledgeBaseIds([]);
    });
    await act(async () => {
      await result.current.handleSubmit("分析费用结构");
    });

    expect(submittedBodies[0]?.knowledge_base_ids).toBeNull();
    expect(submittedBodies[1]?.knowledge_base_ids).toEqual([]);
    expect(submittedBodies[1]?.request_id).not.toBe(
      submittedBodies[0]?.request_id,
    );
  });

  it("主任务中断决策按单票据提交 /interrupts/{ticketId}/decision，失败后重试并刷新最新 Run", async () => {
    const queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    });
    const requests: Array<{
      action: string;
      pathname: string;
    }> = [];
    let attempt = 0;
    let currentRunStatus: Run["status"] = "waiting_for_user_action";
    const waitingRun = makeRun({
      id: "run-approve",
      session_id: "session-cmd",
      status: "waiting_for_user_action",
    });
    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = new URL(getRequestUrl(input), "http://localhost");
        const method = init?.method ?? "GET";
        if (
          url.pathname === "/api/v1/sessions/session-cmd/runs/run-approve" &&
          method === "GET"
        ) {
          return jsonResponse({
            ...waitingRun,
            event_sequence: currentRunStatus === "queued" ? 4 : 3,
            status: currentRunStatus,
          });
        }
        if (url.pathname.endsWith("/decision") && method === "POST") {
          attempt += 1;
          const body = JSON.parse(String(init?.body ?? "{}")) as {
            action: string;
          };
          requests.push({
            action: body.action,
            pathname: url.pathname,
          });
          if (attempt <= 2) {
            return jsonResponse({ detail: "temporary_unavailable" }, 503);
          }
          currentRunStatus = "queued";
          return jsonResponse({
            remaining_pending_count: 0,
            run_id: "run-approve",
            run_status: "queued",
            ticket_id: "call-1",
            ticket_status: "REJECTED",
          });
        }
        return jsonResponse({ detail: "unhandled" }, 404);
      }),
    );

    const options = createOptions({
      isActive: true,
      run: waitingRun,
      status: "waiting_for_user_action",
    });
    const { result } = renderHook(() => useSessionChatCommands(options), {
      wrapper: createWrapper(queryClient),
    });

    await act(async () => {
      await result.current.handleSubmitMainInteractions(
        [{ call_id: "call-1", decision: "approve" }],
        [],
      );
    });
    expect(result.current.mainInteractionsError).toBeTruthy();

    await act(async () => {
      await result.current.handleSubmitMainInteractions(
        [{ call_id: "call-1", decision: "approve" }],
        [],
      );
    });
    expect(requests[1]?.pathname).toBe(
      "/api/v1/sessions/session-cmd/runs/run-approve/interrupts/call-1/decision",
    );

    await act(async () => {
      await result.current.handleSubmitMainInteractions(
        [{ call_id: "call-1", decision: "reject" }],
        [],
      );
    });
    expect(requests[2]?.action).toBe("REJECT");
    expect(result.current.mainInteractionsError).toBeNull();
    expect(options.syncStreamStatus).toHaveBeenCalledWith(
      "run-approve",
      "queued",
    );
  });

  it("失败重试复用 request_id，且当取消在途时共享命令锁阻止并发提交与审批", async () => {
    const queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    });
    const failedRun = makeRun({
      id: "run-failed-1",
      session_id: "session-cmd",
      status: "failed",
    });
    const retryRequestIds: string[] = [];
    let retryAttempt = 0;
    const cancelGate = deferred<Response>();
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = getRequestUrl(input);
      if (url.endsWith("/retry")) {
        retryAttempt += 1;
        const body = JSON.parse(String(init?.body ?? "{}")) as {
          request_id: string;
        };
        retryRequestIds.push(body.request_id);
        if (retryAttempt === 1) {
          return jsonResponse({ detail: "temporary_unavailable" }, 503);
        }
        return jsonResponse(
          makeRun({
            id: "run-retried-2",
            session_id: "session-cmd",
            status: "queued",
          }),
        );
      }
      if (url.endsWith("/cancel")) {
        return cancelGate.promise;
      }
      throw new Error(`Unexpected request: ${url}`);
    });
    vi.stubGlobal("fetch", fetchMock);

    const options = createOptions({
      isActive: false,
      isLatestRun: true,
      run: failedRun,
      status: "failed",
    });
    const { result, rerender } = renderHook(
      (props: UseSessionChatCommandsOptions) => useSessionChatCommands(props),
      {
        initialProps: options,
        wrapper: createWrapper(queryClient),
      },
    );

    act(() => {
      result.current.openRetryDialog();
    });
    expect(result.current.retryOpen).toBe(true);

    // 首次重试失败 -> 保留弹窗与错误并记录 request_id
    await act(async () => {
      await result.current.handleRetry();
    });
    expect(result.current.retryError).toBeTruthy();
    expect(result.current.retryOpen).toBe(true);

    // 二次重试 -> 复用同一 request_id，成功后关闭弹窗并切换新 Run
    await act(async () => {
      await result.current.handleRetry();
    });
    expect(retryRequestIds[1]).toBe(retryRequestIds[0]);
    expect(result.current.retryOpen).toBe(false);
    expect(options.setSelectedRunId).toHaveBeenCalledWith("run-retried-2");

    // 切换至 running 并验证取消命令在途时共享锁阻塞后续提交
    const runningRun = makeRun({
      id: "run-retried-2",
      session_id: "session-cmd",
      status: "running",
    });
    rerender(
      createOptions({
        isActive: true,
        run: runningRun,
        status: "running",
      }),
    );

    let cancelPromise!: Promise<void>;
    act(() => {
      cancelPromise = result.current.handleCancel();
    });
    expect(result.current.stopping).toBe(true);
    expect(result.current.commandPending).toBe(true);

    let blockedSubmit = true;
    await act(async () => {
      blockedSubmit = await result.current.handleSubmit("取消在途时的并发消息");
    });
    expect(blockedSubmit).toBe(false);

    await act(async () => {
      cancelGate.resolve(
        jsonResponse({
          ...runningRun,
          status: "cancelling",
        }),
      );
      await cancelPromise;
    });
    expect(result.current.stopping).toBe(false);
    expect(result.current.commandPending).toBe(false);
  });

  it("显式透传 branch_id，切换分支后同文案不复用旧 request_id", async () => {
    const queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    });
    const submittedBodies: Array<Record<string, unknown>> = [];
    let attempt = 0;
    vi.stubGlobal(
      "fetch",
      vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
        attempt += 1;
        submittedBodies.push(
          JSON.parse(String(init?.body ?? "{}")) as Record<string, unknown>,
        );
        if (attempt === 1) {
          return jsonResponse({ detail: "temporary_unavailable" }, 503);
        }
        return jsonResponse(
          makeRun({
            branch_id: "br-alt",
            id: "run-br-alt",
            session_id: "session-cmd",
            status: "queued",
          }),
        );
      }),
    );

    const { rerender, result } = renderHook(
      (props: UseSessionChatCommandsOptions) => useSessionChatCommands(props),
      {
        initialProps: createOptions({ branchId: "br-main" }),
        wrapper: createWrapper(queryClient),
      },
    );

    await act(async () => {
      await result.current.handleSubmit("跨分支测试消息");
    });
    expect(submittedBodies[0]?.branch_id).toBe("br-main");

    rerender(createOptions({ branchId: "br-alt" }));

    await act(async () => {
      await result.current.handleSubmit("跨分支测试消息");
    });
    expect(submittedBodies[1]?.branch_id).toBe("br-alt");
    expect(submittedBodies[1]?.request_id).not.toBe(
      submittedBodies[0]?.request_id,
    );
  });
});
