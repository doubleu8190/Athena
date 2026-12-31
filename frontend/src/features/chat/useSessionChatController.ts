import { useQueryClient, type InfiniteData } from "@tanstack/react-query";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";

import { sessionFileKeys } from "../files/queryKeys";
import { sessionKeys } from "../sessions/queryKeys";
import { useLatestRun, useRunDetails, useSessionMessages } from "./hooks";
import {
  isActiveRunStatus,
  isTerminalRunStatus,
  selectRunProjection,
  type ConversationMessage,
  type ConversationMessagePage,
  type RunPendingInteraction,
  type RunStatus,
} from "./model";
import { getRun } from "./api";
import { chatKeys } from "./queryKeys";
import {
  fetchTerminalMessagesFallback,
  hasTerminalTargetMessage,
  projectRunStatus,
  type TerminalTargetMatcher,
} from "./runStream";
import type { InteractionDockGroup } from "./InteractionDockCard";
import {
  useRunStream,
  type RunStreamReconcileContext,
} from "./useRunStream";
import {
  useSessionChatCommands,
  type RunSnapshotRefValue,
} from "./useSessionChatCommands";

export interface TerminalMessageFailure {
  kind: "not_found" | "sync_failed";
  runId: string;
}

type MessageInfiniteData = InfiniteData<
  ConversationMessagePage,
  number | undefined
>;

const EMPTY_MESSAGES: ConversationMessage[] = [];
const EMPTY_WORKFLOW_NODE_STEPS: import("./ExecutionProgressAccordion").WorkflowNodeStep[] = [];

type LiveAnnouncementPhase =
  | "starting"
  | "waiting_approval"
  | "waiting_input"
  | "completed"
  | "failed";

// SSE 高频 run_event 对账的合并节流窗口，避免连续事件触发查询失效请求风暴。
const RECONCILE_THROTTLE_MS = 500;

// 首轮无标题会话完成后的有界退避静默复查计划（最多 2 次，title 到达或卸载立即清理）。
export const AUTO_TITLE_RETRY_DELAYS_MS = [1_000, 2_500] as const;

function flattenCachedMessages(
  data: MessageInfiniteData | undefined,
): ConversationMessage[] {
  if (!data) {
    return EMPTY_MESSAGES;
  }
  return data.pages.flatMap((page) => page.items);
}

/**
 * 将自包含终态快照或单次有界兜底获取的消息按 id/sequence 幂等合并进 TanStack Query 缓存：
 * - 已存在的同 id / 同 sequence 消息就地覆盖；
 * - 新增消息写入最新页（pages[0]）并保持既有翻页游标，避免破坏向上加载历史状态。
 */
export function upsertMessagesIntoInfiniteData(
  current: MessageInfiniteData | undefined,
  incoming: readonly ConversationMessage[],
  fallbackNextBeforeSequence: number | null = null,
): MessageInfiniteData | undefined {
  if (incoming.length === 0) {
    return current;
  }
  const deduplicatedBySequence = new Map<number, ConversationMessage>();
  const incomingById = new Map<string, ConversationMessage>();
  for (const message of incoming) {
    deduplicatedBySequence.set(message.sequence, message);
    incomingById.set(message.id, message);
  }
  const normalizedIncoming = Array.from(deduplicatedBySequence.values()).sort(
    (left, right) => left.sequence - right.sequence,
  );
  if (!current || current.pages.length === 0) {
    return {
      pageParams: [undefined],
      pages: [
        {
          items: normalizedIncoming,
          next_before_sequence: fallbackNextBeforeSequence,
        },
      ],
    };
  }
  const matchedIds = new Set<string>();
  const matchedSequences = new Set<number>();
  const updatedPages = current.pages.map((page) => ({
    ...page,
    items: page.items.map((existing) => {
      const replacement =
        incomingById.get(existing.id) ??
        deduplicatedBySequence.get(existing.sequence);
      if (!replacement) {
        return existing;
      }
      matchedIds.add(replacement.id);
      matchedSequences.add(replacement.sequence);
      return replacement;
    }),
  }));
  const additions = normalizedIncoming.filter(
    (message) =>
      !matchedIds.has(message.id) && !matchedSequences.has(message.sequence),
  );
  if (additions.length > 0) {
    const latestPage = updatedPages[0];
    updatedPages[0] = {
      ...latestPage,
      items: [...latestPage.items, ...additions].sort(
        (left, right) => left.sequence - right.sequence,
      ),
      // 仅在空占位页首次填充时采用 fallbackNextBeforeSequence；
      // 已有消息（尤其是 next_before_sequence === null 已触顶历史页）严禁被裁剪快照游标覆写。
      next_before_sequence:
        latestPage.items.length === 0
          ? fallbackNextBeforeSequence
          : latestPage.next_before_sequence,
    };
  }
  return {
    ...current,
    pages: updatedPages,
  };
}

export interface UseSessionChatControllerOptions {
  branchId?: string | null;
  onBranchResolved?: (branchId: string) => void;
  sessionId: string;
  /** 服务端会话标题：null 表示尚无标题，undefined 表示会话详情仍在加载中。 */
  sessionTitle: string | null | undefined;
}

/**
 * 会话工作台控制器 Hook：
 * 统一封装 SSE 实时流连接与单调快照投影、自包含终态快照内联落盘、单次有界终态兜底刷新、
 * 500ms 精细化节流对账、首轮异步自动标题静默刷新、5 节点 aria-live 无障碍通告，
 * 并将用户命令、幂等指纹与主/子智能体审批委托给 useSessionChatCommands。
 */
export function useSessionChatController({
  branchId = null,
  onBranchResolved,
  sessionId,
  sessionTitle,
}: UseSessionChatControllerOptions) {
  const queryClient = useQueryClient();

  const [terminalMessageFailure, setTerminalMessageFailure] =
    useState<TerminalMessageFailure | null>(null);
  const [terminalMessageRetry, setTerminalMessageRetry] = useState(0);
  const [selectedRunId, setSelectedRunId] = useState<string | null>(null);
  const [liveAnnouncement, setLiveAnnouncement] = useState("");
  const prevBranchIdRef = useRef<string | null>(branchId);

  useEffect(() => {
    const prev = prevBranchIdRef.current;
    prevBranchIdRef.current = branchId;
    if (prev !== null && prev !== branchId) {
      setSelectedRunId(null);
      setTerminalMessageFailure(null);
    }
  }, [branchId]);

  const runSnapshotRef = useRef<RunSnapshotRefValue>({
    run: null,
    status: null,
    streamRunId: null,
    streamStatus: null,
  });
  const settledTerminalRunsRef = useRef(new Set<string>());
  // 记录每个终态 Run 已执行过单次有界兜底的 retry 序号，防止后台 Run 查询刷新重复触发自动兜底，
  // 同时允许用户点击手动重试按钮（terminalMessageRetry 递增）发起下一次单次有界拉取。
  const attemptedTerminalFallbackRef = useRef(new Map<string, number>());
  const settleStreamTerminalRef = useRef<
    (runId: string, status: RunStatus) => void
  >(() => {});
  // 用 ref 读取最新瞬时文本，避免终态关流 flush 最后一帧草稿时误取消或重复触发终态单次兜底。
  const transientTextRef = useRef("");
  const reconcileTimerRef = useRef<number | null>(null);
  // 同一节流窗口内若先收到纯进度事件、后收到需刷新消息的事件，合并保留消息失效意图不丢失。
  const pendingMessagesReconcileRef = useRef(false);

  // 自动标题静默刷新状态：
  // - autoTitleFinishedRunIdsRef 仅在「标题已非空」或「全部退避次数执行完毕」后写入，
  //   避免 React.StrictMode 双挂载清理定时器后被误判为已完成而永久丢失退避调度；
  // - autoTitleImmediateRunIdsRef 仅用于去重首拍即时刷新，防止双挂载重复失效同一缓存。
  const latestSessionTitleRef = useRef<string | null | undefined>(sessionTitle);
  latestSessionTitleRef.current = sessionTitle;
  const autoTitleTimerRef = useRef<number | null>(null);
  const autoTitleFinishedRunIdsRef = useRef(new Set<string>());
  const autoTitleImmediateRunIdsRef = useRef(new Set<string>());

  // 仅在 5 个生命周期节点更新的无障碍播报追踪引用，杜绝按流式 Token 刷屏。
  const livePhaseKeyRef = useRef<string | null>(null);
  const observedActiveRunIdsRef = useRef(new Set<string>());

  const messagesQuery = useSessionMessages(sessionId, true, branchId);
  const {
    data: messagesData,
    fetchNextPage: fetchNextMessagesPage,
    isFetchedAfterMount: messagesFetchedAfterMount,
    isFetching: messagesFetching,
    isPending: messagesPending,
    refetch: refetchMessages,
  } = messagesQuery;
  const handleLoadMoreMessages = useCallback(() => {
    void fetchNextMessagesPage();
  }, [fetchNextMessagesPage]);
  const handleRetryMessages = useCallback(() => {
    void refetchMessages();
  }, [refetchMessages]);

  const latestRuns = useLatestRun(sessionId, true, branchId);
  const {
    isError: latestRunsIsError,
    isSuccess: latestRunsIsSuccess,
    refetch: refetchLatestRunsQuery,
  } = latestRuns;
  const latestRun = latestRuns.data?.items[0] ?? null;
  const currentRunId = selectedRunId ?? latestRun?.id ?? null;
  const runDetails = useRunDetails(sessionId, currentRunId);
  const {
    isError: runDetailsIsError,
    refetch: refetchRunDetailsQuery,
  } = runDetails;
  const refetchLatestRuns = useCallback(() => {
    void refetchLatestRunsQuery();
  }, [refetchLatestRunsQuery]);
  const refetchRunDetails = useCallback(() => {
    void refetchRunDetailsQuery();
  }, [refetchRunDetailsQuery]);
  const retryTerminalReconcile = useCallback(() => {
    setTerminalMessageRetry((attempt) => attempt + 1);
  }, []);
  const run = selectRunProjection(
    currentRunId,
    latestRun,
    runDetails.data ?? null,
  );

  const clearReconcileTimer = useCallback(() => {
    if (reconcileTimerRef.current !== null) {
      window.clearTimeout(reconcileTimerRef.current);
      reconcileTimerRef.current = null;
    }
    pendingMessagesReconcileRef.current = false;
  }, []);

  const clearAutoTitleTimer = useCallback(() => {
    if (autoTitleTimerRef.current !== null) {
      window.clearTimeout(autoTitleTimerRef.current);
      autoTitleTimerRef.current = null;
    }
  }, []);

  const invalidateRunQueries = useCallback(
    (options?: { includeMessages?: boolean }) => {
      const includeMessages = options?.includeMessages ?? true;
      void queryClient.invalidateQueries({
        queryKey: chatKeys.latestRun(sessionId, branchId),
      });
      if (includeMessages) {
        void queryClient.invalidateQueries({
          queryKey: chatKeys.messages(sessionId, branchId),
        });
      }
      if (currentRunId) {
        void queryClient.invalidateQueries({
          queryKey: chatKeys.run(sessionId, currentRunId),
        });
        void queryClient.invalidateQueries({
          queryKey: chatKeys.toolCalls(sessionId, currentRunId),
        });
      }
    },
    [branchId, currentRunId, queryClient, sessionId],
  );

  const flushReconcile = useCallback(() => {
    clearReconcileTimer();
    invalidateRunQueries({ includeMessages: true });
  }, [clearReconcileTimer, invalidateRunQueries]);

  const scheduleReconcile = useCallback(
    (context?: RunStreamReconcileContext) => {
      if (context?.forceMessages) {
        pendingMessagesReconcileRef.current = true;
      }
      if (reconcileTimerRef.current !== null) {
        return;
      }
      reconcileTimerRef.current = window.setTimeout(() => {
        reconcileTimerRef.current = null;
        const includeMessages = pendingMessagesReconcileRef.current;
        pendingMessagesReconcileRef.current = false;
        invalidateRunQueries({ includeMessages });
      }, RECONCILE_THROTTLE_MS);
    },
    [invalidateRunQueries],
  );

  useEffect(
    () => () => {
      clearReconcileTimer();
    },
    [clearReconcileTimer, currentRunId, sessionId],
  );

  const refreshReasoning = useCallback((runId: string) => {
    void queryClient.invalidateQueries({ queryKey: chatKeys.reasoning(sessionId, runId) });
  }, [queryClient, sessionId]);

  const stream = useRunStream({
    onReasoningChanged: refreshReasoning,
    onReconcile: scheduleReconcile,
    runId: currentRunId,
    sessionId,
    status: run?.status ?? null,
  });
  const {
    closeTerminal: closeStreamTerminal,
    settleTerminal: settleStreamTerminal,
    syncStatus: syncStreamStatus,
  } = stream;
  settleStreamTerminalRef.current = settleStreamTerminal;

  const streamMatchesRun = stream.state.runId === currentRunId;
  const streamWorkflowNodeSteps = streamMatchesRun
    ? stream.state.workflowNodeSteps
    : EMPTY_WORKFLOW_NODE_STEPS;
  const transientText = streamMatchesRun ? stream.state.transientText : "";
  transientTextRef.current = transientText;
  // SSE 先驱动中间状态；服务端查询确认终态后，终态必须覆盖残留的 live 状态。
  const status = projectRunStatus({
    queryStatus: run?.status ?? null,
    runId: currentRunId,
    streamRunId: stream.state.runId,
    streamStatus: stream.state.status,
  });
  const isActive = isActiveRunStatus(status);
  const isWaitingUserAction = status === "waiting_for_user_action";

  const isLatestRun = Boolean(run && latestRun?.id === run.id);

  runSnapshotRef.current = {
    run,
    status,
    streamRunId: stream.state.runId,
    streamStatus: stream.state.status,
  };

  // 首轮异步自动标题静默刷新：
  // 1) 一旦 session.title 变为非空（自动标题到达或用户手动改名），立即停止并标记本轮复查完成；
  // 2) 当会话已加载且 title === null 且主 Run 进入 completed 时，先立刻通过 sessionKeys.all
  //    一次性失效会话详情与侧栏列表缓存，再按 1000ms -> 2500ms 最多静默复查 2 次；
  // 3) 仅在标题非空或 2 次退避全部执行完毕后写入完成集合，确保 StrictMode 双挂载清理定时器后能恢复调度。
  useEffect(() => {
    if (typeof sessionTitle === "string" && sessionTitle.trim().length > 0) {
      clearAutoTitleTimer();
      if (currentRunId) {
        autoTitleFinishedRunIdsRef.current.add(`${sessionId}:${currentRunId}`);
      }
      return;
    }

    if (!currentRunId || status !== "completed" || sessionTitle !== null) {
      clearAutoTitleTimer();
      return;
    }

    const autoTitleKey = `${sessionId}:${currentRunId}`;
    if (autoTitleFinishedRunIdsRef.current.has(autoTitleKey)) {
      return;
    }

    let cancelled = false;
    const refreshSessionsSilently = () => {
      if (cancelled || latestSessionTitleRef.current !== null) {
        clearAutoTitleTimer();
        return;
      }
      // sessionKeys.all (["sessions"]) 已覆盖 session detail 与会话列表，避免重复失效。
      void queryClient.invalidateQueries({
        queryKey: sessionKeys.all,
      });
    };

    if (!autoTitleImmediateRunIdsRef.current.has(autoTitleKey)) {
      autoTitleImmediateRunIdsRef.current.add(autoTitleKey);
      refreshSessionsSilently();
    }

    const scheduleNextRetry = (attemptIndex: number) => {
      if (cancelled) {
        return;
      }
      if (attemptIndex >= AUTO_TITLE_RETRY_DELAYS_MS.length) {
        autoTitleFinishedRunIdsRef.current.add(autoTitleKey);
        return;
      }
      clearAutoTitleTimer();
      autoTitleTimerRef.current = window.setTimeout(() => {
        autoTitleTimerRef.current = null;
        if (cancelled) {
          return;
        }
        if (latestSessionTitleRef.current !== null) {
          if (
            typeof latestSessionTitleRef.current === "string" &&
            latestSessionTitleRef.current.trim().length > 0
          ) {
            autoTitleFinishedRunIdsRef.current.add(autoTitleKey);
          }
          return;
        }
        refreshSessionsSilently();
        scheduleNextRetry(attemptIndex + 1);
      }, AUTO_TITLE_RETRY_DELAYS_MS[attemptIndex]);
    };

    scheduleNextRetry(0);

    return () => {
      cancelled = true;
      clearAutoTitleTimer();
    };
  }, [
    clearAutoTitleTimer,
    currentRunId,
    queryClient,
    sessionId,
    sessionTitle,
    status,
  ]);

  // 5 节点无障碍状态通告：仅在开始生成 / 等待工具审批 / 等待补充信息 / 生成完成 / 执行失败变化时更新，绝不按流式 Token 刷屏。
  const hasMainPendingApprovals = Boolean(
    run?.pending_interactions?.some((item) => item.type === "tool_approval"),
  );
  useEffect(() => {
    if (!currentRunId || !status) {
      return;
    }
    if (isActiveRunStatus(status)) {
      observedActiveRunIdsRef.current.add(currentRunId);
    }

    let phase: LiveAnnouncementPhase | null = null;
    let message = "";
    if (status === "waiting_for_user_action" && hasMainPendingApprovals) {
      phase = "waiting_approval";
      message = "等待工具审批，请确认操作";
    } else if (status === "waiting_for_user_action") {
      phase = "waiting_input";
      message = "等待补充信息，请回复后继续";
    } else if (status === "queued" || status === "running") {
      phase = "starting";
      message = "开始生成回复";
    } else if (
      status === "completed" &&
      observedActiveRunIdsRef.current.has(currentRunId)
    ) {
      phase = "completed";
      message = "回复已生成完成";
    } else if (
      status === "failed" &&
      observedActiveRunIdsRef.current.has(currentRunId)
    ) {
      phase = "failed";
      message = "任务执行失败";
    }

    if (!phase) {
      return;
    }
    const phaseKey = `${currentRunId}:${phase}`;
    if (livePhaseKeyRef.current === phaseKey) {
      return;
    }
    livePhaseKeyRef.current = phaseKey;
    setLiveAnnouncement(message);
  }, [currentRunId, hasMainPendingApprovals, status]);

  // 终态收敛与单次有界兜底：取消与失败态保留未完成草稿，完成态单次有界核对权威消息。
  useEffect(() => {
    if (!currentRunId || !status || !isTerminalRunStatus(status)) {
      return;
    }
    const terminalRunId = currentRunId;
    const terminalStatus = status;

    closeStreamTerminal(terminalRunId, terminalStatus);
    if (reconcileTimerRef.current !== null) {
      clearReconcileTimer();
      invalidateRunQueries({ includeMessages: false });
    }
    // 刷新和终态恢复都重新读取服务端文件发布记录，确保产物立即同步至文件抽屉与附件菜单。
    void queryClient.invalidateQueries({
      queryKey: sessionFileKeys.list(sessionId),
    });
    if (terminalStatus !== "completed") {
      return;
    }

    const terminalKey = `${terminalRunId}:${terminalStatus}`;
    if (settledTerminalRunsRef.current.has(terminalKey)) {
      setTerminalMessageFailure((prev) =>
        prev?.runId === terminalRunId ? null : prev,
      );
      return;
    }

    const matcher: TerminalTargetMatcher = {
      runId: terminalRunId,
      status: "completed",
    };
    const cachedMessages = flattenCachedMessages(
      (messagesData as unknown as MessageInfiniteData | undefined) ??
        queryClient.getQueryData<MessageInfiniteData>(
          chatKeys.messages(sessionId, branchId),
        ),
    );
    const wasObservedLive =
      observedActiveRunIdsRef.current.has(terminalRunId) || streamMatchesRun;
    if (hasTerminalTargetMessage(cachedMessages, matcher)) {
      settledTerminalRunsRef.current.add(terminalKey);
      setTerminalMessageFailure(null);
      settleStreamTerminal(terminalRunId, terminalStatus);
      return;
    }

    // 页面刷新直达已终态 Run（无活跃 SSE 流、无未落盘草稿且非手动重试）：复用首屏 useSessionMessages，不重复请求。
    if (
      !wasObservedLive &&
      !transientTextRef.current &&
      terminalMessageRetry === 0
    ) {
      if (messagesPending || messagesFetching) {
        return;
      }
      if (messagesFetchedAfterMount) {
        settledTerminalRunsRef.current.add(terminalKey);
        setTerminalMessageFailure(null);
        settleStreamTerminal(terminalRunId, terminalStatus);
        return;
      }
    }

    // 当前 retry 序号已触发过单次有界兜底时不再因后台 Run 详情刷新自动重发，等待用户显式点击重试。
    const attemptedFallbacks = attemptedTerminalFallbackRef.current;
    if (attemptedFallbacks.get(terminalKey) === terminalMessageRetry) {
      return;
    }
    attemptedFallbacks.set(terminalKey, terminalMessageRetry);

    let active = true;
    let completed = false;
    setTerminalMessageFailure(null);
    void fetchTerminalMessagesFallback(sessionId, matcher, branchId)
      .then((result) => {
        completed = true;
        if (!active) {
          return;
        }
        queryClient.setQueryData<MessageInfiniteData>(
          chatKeys.messages(sessionId, branchId),
          (current) =>
            upsertMessagesIntoInfiniteData(
              current,
              result.page.items,
              result.page.next_before_sequence,
            ),
        );
        if (result.targetFound) {
          settledTerminalRunsRef.current.add(terminalKey);
          setTerminalMessageFailure(null);
          settleStreamTerminal(terminalRunId, terminalStatus);
          return;
        }
        setTerminalMessageFailure({
          kind: "not_found",
          runId: terminalRunId,
        });
        void queryClient.invalidateQueries({
          queryKey: chatKeys.messages(sessionId, branchId),
          refetchType: "none",
        });
      })
      .catch(() => {
        completed = true;
        if (active) {
          setTerminalMessageFailure({
            kind: "sync_failed",
            runId: terminalRunId,
          });
        }
      });
    return () => {
      active = false;
      if (
        !completed &&
        attemptedFallbacks.get(terminalKey) === terminalMessageRetry
      ) {
        attemptedFallbacks.delete(terminalKey);
      }
    };
  }, [
    branchId,
    clearReconcileTimer,
    closeStreamTerminal,
    currentRunId,
    invalidateRunQueries,
    messagesData,
    messagesFetchedAfterMount,
    messagesFetching,
    messagesPending,
    queryClient,
    sessionId,
    settleStreamTerminal,
    status,
    streamMatchesRun,
    terminalMessageRetry,
  ]);

  // 切换会话时清空上一个会话残留的终态消息失败提示
  useEffect(() => {
    setTerminalMessageFailure(null);
  }, [sessionId]);

  const messages = useMemo(
    () =>
      [
        ...flattenCachedMessages(
          messagesData as MessageInfiniteData | undefined,
        ),
      ].sort(
        (left, right) => left.sequence - right.sequence,
      ),
    [messagesData],
  );

  const questionText = useMemo(
    () =>
      run?.pending_interactions?.find(
        (item) => item.type === "user_input" && item.input_payload,
      )?.input_payload?.question_text ?? null,
    [run?.pending_interactions],
  );

  const mainPendingInteractions = useMemo<RunPendingInteraction[]>(() => {
    if (!isWaitingUserAction || !run) {
      return [];
    }
    return run.pending_interactions ?? [];
  }, [isWaitingUserAction, run]);

  const hasMainPendingInteractions =
    isWaitingUserAction && mainPendingInteractions.length > 0;
  const hasPendingInteractions = hasMainPendingInteractions;

  const commands = useSessionChatCommands({
    branchId,
    flushReconcile,
    hasPendingInteractions,
    isActive,
    isLatestRun,
    latestRunsIsSuccess,
    onBranchResolved,
    run,
    runSnapshotRef,
    sessionId,
    setSelectedRunId,
    status,
    syncStreamStatus,
  });

  const interactionDockGroups = useMemo<InteractionDockGroup[]>(() => {
    const groups: InteractionDockGroup[] = [];
    if (hasMainPendingInteractions && run) {
      groups.push({
        error: commands.mainInteractionsError,
        interactions: mainPendingInteractions,
        runId: run.id,
        sourceKind: "main",
        submitting: commands.submittingMainInteractions || commands.commandPending,
      });
    }
    return groups;
  }, [
    commands.commandPending,
    commands.mainInteractionsError,
    commands.submittingMainInteractions,
    hasMainPendingInteractions,
    mainPendingInteractions,
    run,
  ]);

  const streamNotice = streamMatchesRun ? stream.state.notice : null;
  const transientUnfinished =
    Boolean(transientText) && (status === "failed" || status === "cancelled");
  const currentRunModelLabel = null;

  const selectBranchRun = useCallback((runId: string | null) => {
    setSelectedRunId(runId);
    setTerminalMessageFailure(null);
  }, []);

  const handleInterruptDecisionSubmitted = useCallback(
    async (targetRunId: string) => {
      try {
        const nextRun = await getRun(sessionId, targetRunId);
        queryClient.setQueryData(chatKeys.run(sessionId, targetRunId), nextRun);
        syncStreamStatus(targetRunId, nextRun.status);
      } finally {
        flushReconcile();
      }
    },
    [flushReconcile, queryClient, sessionId, syncStreamStatus],
  );

  return {
    ...commands,
    currentRunId,
    currentRunModelLabel,
    handleInterruptDecisionSubmitted,
    handleLoadMoreMessages,
    handleRetryMessages,
    hasPendingInteractions,
    interactionDockGroups,
    isActive,
    isLatestRun,
    isWaitingUserAction,
    latestRunsIsError,
    liveAnnouncement,
    mainPendingInteractions,
    messages,
    messagesQuery,
    questionText,
    refetchLatestRuns,
    refetchRunDetails,
    retryTerminalReconcile,
    run,
    runDetailsIsError,
    selectBranchRun,
    status,
    streamNotice,
    streamWorkflowNodeSteps,
    terminalMessageFailure,
    get liveReasoning() {
      return stream.reasoning;
    },
    transientText,
    transientUnfinished,
  };
}
