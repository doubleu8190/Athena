import { useQueryClient, type InfiniteData } from "@tanstack/react-query";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";

import { sessionFileKeys } from "../files/queryKeys";
import { sessionKeys } from "../sessions/queryKeys";
import { findQuestionText } from "./ChatMessageList";
import { useLatestRun, useRunDetails, useSessionMessages } from "./hooks";
import {
  isActiveRunStatus,
  isTerminalRunStatus,
  mergeConversationMessages,
  selectRunProjection,
  shouldApplyStreamSnapshot,
  type ConversationMessage,
  type ConversationMessagePage,
  type PendingSubagentApproval,
  type PendingSubagentInput,
  type Run,
  type RunListResponse,
  type RunEvent,
  type RunPendingInteraction,
  type RunSnapshotPayload,
  type RunStreamMessage,
  type RunStatus,
  type SubagentTaskSummary,
} from "./model";
import { chatKeys } from "./queryKeys";
import {
  completedEventAssistantMessageId,
  failedEventReportMessageId,
  fetchTerminalMessagesFallback,
  hasTerminalTargetMessage,
  projectRunStatus,
  resolveSelfContainedTerminalSnapshot,
  toConversationMessageFromSnapshot,
  type TerminalTargetMatcher,
} from "./runStream";
import type { InteractionDockGroup } from "./InteractionDockCard";
import {
  useRunStream,
  type RunStreamReconcileContext,
} from "./useRunStream";
import {
  patchCachedRunProjection,
  useSessionChatCommands,
  type RunSnapshotRefValue,
} from "./useSessionChatCommands";

export interface TerminalMessageFailure {
  kind: "not_found" | "sync_failed";
  runId: string;
}

export interface SubagentPendingInteractionGroup {
  interactions: RunPendingInteraction[];
  subRunId: string;
  subagentName: string;
  taskSummary: string;
}

type MessageInfiniteData = InfiniteData<
  ConversationMessagePage,
  number | undefined
>;

const EMPTY_MESSAGE_PAGES: ConversationMessagePage[] = [];
const EMPTY_MESSAGES: ConversationMessage[] = [];
const EMPTY_RUN_STREAM_MESSAGES: RunStreamMessage[] = [];
const EMPTY_RUN_EVENTS: RunEvent[] = [];
const EMPTY_WORKFLOW_NODE_STEPS: import("./ExecutionProgressAccordion").WorkflowNodeStep[] = [];
const EMPTY_SUBAGENT_TASKS: SubagentTaskSummary[] = [];
const EMPTY_PENDING_SUBAGENT_INPUTS: PendingSubagentInput[] = [];
const EMPTY_PENDING_SUBAGENT_APPROVALS: PendingSubagentApproval[] = [];

type LiveAnnouncementPhase =
  | "starting"
  | "waiting_approval"
  | "waiting_input"
  | "completed"
  | "failed";

// SSE 高频 run_event 对账的合并节流窗口，避免连续事件触发查询失效请求风暴。
const RECONCILE_THROTTLE_MS = 500;

// 收到终态 run_event 预告后等待紧随其后的自包含终态 snapshot 的保护超时；
// 后端通常在同一循环内连续 yield，若流先 EOF/error 则立即接管，超时后关闭连接走单次有界兜底。
export const TERMINAL_SNAPSHOT_GRACE_MS = 300;

// 仅推进任务状态、工具调用进度、审批中间态、子智能体状态或上下文压缩的事件不会新增会话消息；
// completed/failed 终态消息由自包含终态快照或单次有界兜底独占负责，同样避免节流窗口触发重复消息页重拉。
const PROGRESS_ONLY_RUN_EVENT_TYPES: ReadonlySet<string> = new Set([
  "started",
  "tool_call_started",
  "tool_call_finished",
  "tool_approval_decided",
  "approval_resumed",
  "cancel_requested",
  "compression_started",
  "run_reasoning_round_saved",
  "compression_completed",
  "compression_failed",
  "waiting_for_subagents",
  "subagents_resumed",
  "subagent_status_changed",
  "completed",
  "failed",
]);

function shouldReconcileMessages(
  context?: RunStreamReconcileContext,
): boolean {
  // 缺省上下文、显式 forceMessages、终态/等待态或未知新事件类型均保守全量失效消息流。
  if (!context || context.forceMessages || !context.eventType) {
    return true;
  }
  return !PROGRESS_ONLY_RUN_EVENT_TYPES.has(context.eventType);
}

// 首轮无标题会话完成后的有界退避静默复查计划（最多 2 次，title 到达或卸载立即清理）。
export const AUTO_TITLE_RETRY_DELAYS_MS = [1_000, 2_500] as const;

// 主 Run 已进入终态（如 cancelled/failed）但子智能体仍在协作停止（cancelling）时，父 SSE 已关闭；
// 通过有界轮询定期刷新父 Run 详情与最新列表，确保子任务收敛至终态后主卡片状态与耗时同步更新。
export const TERMINAL_SUBAGENT_POLL_INTERVAL_MS = 1_500;
export const MAX_TERMINAL_SUBAGENT_POLL_ATTEMPTS = 20;

function flattenCachedMessages(
  data: MessageInfiniteData | undefined,
): ConversationMessage[] {
  if (!data) {
    return EMPTY_MESSAGES;
  }
  return data.pages.flatMap((page) => page.items);
}

function messageCarriesFileArtifact(message: ConversationMessage): boolean {
  return message.parts.some(
    (part) =>
      part.type === "file_ref" ||
      (part.type === "tool_result" && part.artifacts.length > 0),
  );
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

  const [focusedDockRunId, setFocusedDockRunId] = useState<string | null>(null);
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
      setFocusedDockRunId(null);
    }
  }, [branchId]);

  const runSnapshotRef = useRef<RunSnapshotRefValue>({
    run: null,
    status: null,
    streamRunId: null,
    streamStatus: null,
  });
  const settledTerminalRunsRef = useRef(new Set<string>());
  // 记录终态快照中出现无法解析消息（has_unparseable_messages）的 Run，禁止终态 effect 因缓存已含部分合法消息而跳过权威补拉。
  const unparseableTerminalRunsRef = useRef(new Set<string>());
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
  const pendingSubRunIdsRef = useRef(new Set<string>());
  const suppressNextScheduledReconcileRef = useRef(false);
  // 记录运行中 live snapshot 已处理过的新消息 ID，防止周期快照重复失效或重复合并。
  const requestedSnapshotMessageIdsRef = useRef(new Set<string>());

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
    pendingSubRunIdsRef.current.clear();
  }, []);

  const clearAutoTitleTimer = useCallback(() => {
    if (autoTitleTimerRef.current !== null) {
      window.clearTimeout(autoTitleTimerRef.current);
      autoTitleTimerRef.current = null;
    }
  }, []);

  const invalidateSubRunQueries = useCallback(
    (subRunIds: Iterable<string>) => {
      const uniqueIds = new Set<string>();
      for (const id of subRunIds) {
        if (id) {
          uniqueIds.add(id);
        }
      }
      for (const subRunId of uniqueIds) {
        void queryClient.invalidateQueries({
          queryKey: chatKeys.run(sessionId, subRunId),
        });
        void queryClient.invalidateQueries({
          queryKey: chatKeys.toolCalls(sessionId, subRunId),
        });
        void queryClient.invalidateQueries({
          queryKey: chatKeys.reasoning(sessionId, subRunId),
        });
      }
    },
    [queryClient, sessionId],
  );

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

  // 命令纠偏以及等待态/取消态快照需要零延迟全量刷新（含消息流与积压的子任务缓存），先清掉尚未触发的节流定时器避免重复请求。
  const flushReconcile = useCallback(() => {
    const pendingSubIds = Array.from(pendingSubRunIdsRef.current);
    clearReconcileTimer();
    invalidateRunQueries({ includeMessages: true });
    if (pendingSubIds.length > 0) {
      invalidateSubRunQueries(pendingSubIds);
    }
  }, [clearReconcileTimer, invalidateRunQueries, invalidateSubRunQueries]);

  // 高频连续 SSE run_event 在 500ms 窗口内合并，并按事件语义决定是否连带刷新历史消息流与对应子任务缓存。
  const scheduleReconcile = useCallback(
    (context?: RunStreamReconcileContext) => {
      if (suppressNextScheduledReconcileRef.current) {
        suppressNextScheduledReconcileRef.current = false;
        return;
      }
      if (shouldReconcileMessages(context)) {
        pendingMessagesReconcileRef.current = true;
      }
      if (context?.subRunId) {
        pendingSubRunIdsRef.current.add(context.subRunId);
      }
      if (reconcileTimerRef.current !== null) {
        return;
      }
      reconcileTimerRef.current = window.setTimeout(() => {
        reconcileTimerRef.current = null;
        const includeMessages = pendingMessagesReconcileRef.current;
        const subRunIds = Array.from(pendingSubRunIdsRef.current);
        pendingMessagesReconcileRef.current = false;
        pendingSubRunIdsRef.current.clear();
        invalidateRunQueries({ includeMessages });
        if (subRunIds.length > 0) {
          invalidateSubRunQueries(subRunIds);
        }
      }, RECONCILE_THROTTLE_MS);
    },
    [invalidateRunQueries, invalidateSubRunQueries],
  );

  useEffect(() => {
    // 卸载或切换 sessionId / currentRunId 时立即清理对账节流定时器与快照消息补拉去重集。
    const requestedSnapshotMessageIds = requestedSnapshotMessageIdsRef.current;
    return () => {
      suppressNextScheduledReconcileRef.current = false;
      requestedSnapshotMessageIds.clear();
      clearReconcileTimer();
    };
  }, [clearReconcileTimer, currentRunId, sessionId]);

  const handleStreamSnapshot = useCallback(
    (snapshot: RunSnapshotPayload) => {
      if (!currentRunId) {
        return;
      }
      const existingRun = selectRunProjection(
        currentRunId,
        queryClient
          .getQueryData<RunListResponse>(chatKeys.latestRun(sessionId, branchId))
          ?.items.find((item) => item.id === currentRunId) ?? null,
        queryClient.getQueryData<Run>(chatKeys.run(sessionId, currentRunId)) ??
          null,
      );
      const snapshotAccepted =
        !existingRun || shouldApplyStreamSnapshot(existingRun, snapshot);

      // SSE 快照包含子任务、并发 HITL 及终态消息 ID 投影；写入前校验单调性，禁止终态、取消态或旧序号回退覆盖。
      patchCachedRunProjection(queryClient, sessionId, currentRunId, (existing) =>
        shouldApplyStreamSnapshot(existing, snapshot)
          ? {
              ...existing,
              assistant_message_id: snapshot.assistant_message_id,
              event_sequence: snapshot.event_sequence,
              has_reasoning: snapshot.has_reasoning ?? existing.has_reasoning,
              pending_subagent_approvals:
                snapshot.pending_subagent_approvals ??
                EMPTY_PENDING_SUBAGENT_APPROVALS,
              pending_subagent_inputs:
                snapshot.pending_subagent_inputs ?? EMPTY_PENDING_SUBAGENT_INPUTS,
              response_message_id: snapshot.response_message_id,
              status: snapshot.status,
              subagent_tasks: snapshot.subagent_tasks ?? EMPTY_SUBAGENT_TASKS,
            }
          : existing,
        branchId,
      );

      // 等待人工处理或取消态快照随后会关闭 SSE，立即刷新完整对账并同步失效已展开子任务缓存。
      if (
        snapshot.status === "waiting_for_user_action" ||
        snapshot.status === "cancelled"
      ) {
        suppressNextScheduledReconcileRef.current = true;
        const snapshotSubIds = (snapshot.subagent_tasks ?? []).map(
          (task) => task.sub_run_id,
        );
        flushReconcile();
        if (snapshotSubIds.length > 0) {
          invalidateSubRunQueries(snapshotSubIds);
        }
        return;
      }

      // completed / failed 终态快照优先直接消费内联完整消息（含 parts），零额外 /events 或 /messages 往返；
      // 仅当目标消息因 >512KB 被裁剪未包含在快照内，或快照内存在无法解析的消息（如未知 part）时，交由终态 effect 执行单次有界 GET /messages 兜底。
      if (snapshot.status === "completed" || snapshot.status === "failed") {
        suppressNextScheduledReconcileRef.current = true;
        const subIdsToRefresh = [
          ...pendingSubRunIdsRef.current,
          ...(snapshot.subagent_tasks ?? []).map((task) => task.sub_run_id),
        ];
        clearReconcileTimer();
        if (subIdsToRefresh.length > 0) {
          invalidateSubRunQueries(subIdsToRefresh);
        }
        const terminalKey = `${currentRunId}:${snapshot.status}`;
        if (snapshot.has_unparseable_messages) {
          unparseableTerminalRunsRef.current.add(terminalKey);
        }
        const statusConsistent =
          !existingRun ||
          !isTerminalRunStatus(existingRun.status) ||
          existingRun.status === snapshot.status;
        if (statusConsistent) {
          const resolved = resolveSelfContainedTerminalSnapshot(
            snapshot,
            currentRunId,
            existingRun?.trigger_message_id ?? null,
          );
          if (resolved) {
            queryClient.setQueryData<MessageInfiniteData>(
              chatKeys.messages(sessionId, branchId),
              (current) =>
                upsertMessagesIntoInfiniteData(
                  current,
                  resolved.messages,
                  snapshot.messages_before_sequence,
                ),
            );
            settledTerminalRunsRef.current.add(terminalKey);
            setTerminalMessageFailure(null);
            settleStreamTerminalRef.current(currentRunId, snapshot.status);
          } else {
            // 终态快照因 >512KB 裁剪或包含无法解析消息无法直接收敛时，先并入其余合法消息，保留 transientText 等待单次兜底。
            const snapshotMessages = snapshot.messages.map((message) =>
              toConversationMessageFromSnapshot(message, currentRunId),
            );
            if (snapshotMessages.length > 0) {
              queryClient.setQueryData<MessageInfiniteData>(
                chatKeys.messages(sessionId, branchId),
                (current) =>
                  upsertMessagesIntoInfiniteData(
                    current,
                    snapshotMessages,
                    snapshot.messages_before_sequence,
                  ),
              );
            }
          }
        }
        // 无报告普通 failed 不会进入 fetchTerminalMessagesFallback，若其快照内含不可解析消息则在此顺带刷新消息流。
        const needsFailedMessageFallback = Boolean(
          snapshot.has_unparseable_messages &&
            snapshot.status === "failed" &&
            !snapshot.response_message_id &&
            !failedEventReportMessageId(snapshot.events, currentRunId),
        );
        // 仅刷新 Run 详情与工具调用元数据（usage / finished_at / toolCalls），避免重复触发 /messages 查询。
        invalidateRunQueries({ includeMessages: needsFailedMessageFallback });
        return;
      }

      // 运行中快照出现未缓存新消息：直接将自包含结构化消息写入缓存，有文件产物时同步刷新文件列表；
      // 若快照内存在无法解析的消息（如未知 part），合并其余合法消息后触发 /messages 与 /files 补拉避免静默丢消息。
      if (
        !snapshotAccepted ||
        (snapshot.messages.length === 0 && !snapshot.has_unparseable_messages)
      ) {
        return;
      }
      const cachedMessages = queryClient.getQueryData<MessageInfiniteData>(
        chatKeys.messages(sessionId, branchId),
      );
      // 首屏消息缓存尚未就绪时不重复失效，避免冷启动首帧并发重拉。
      if (!cachedMessages) {
        return;
      }
      const cachedMessageIds = new Set<string>();
      for (const page of cachedMessages.pages) {
        for (const message of page.items) {
          cachedMessageIds.add(message.id);
        }
      }
      const selfContainedUnseen: ConversationMessage[] = [];
      for (const message of snapshot.messages) {
        if (
          cachedMessageIds.has(message.id) ||
          requestedSnapshotMessageIdsRef.current.has(message.id)
        ) {
          continue;
        }
        selfContainedUnseen.push(
          toConversationMessageFromSnapshot(message, currentRunId),
        );
      }
      if (selfContainedUnseen.length > 0) {
        for (const message of selfContainedUnseen) {
          requestedSnapshotMessageIdsRef.current.add(message.id);
        }
        queryClient.setQueryData<MessageInfiniteData>(
          chatKeys.messages(sessionId, branchId),
          (current) =>
            upsertMessagesIntoInfiniteData(
              current,
              selfContainedUnseen,
              snapshot.messages_before_sequence,
            ),
        );
      }
      if (snapshot.has_unparseable_messages) {
        void queryClient.invalidateQueries({
          queryKey: chatKeys.messages(sessionId, branchId),
        });
      }
      if (
        snapshot.has_unparseable_messages ||
        selfContainedUnseen.some(messageCarriesFileArtifact)
      ) {
        void queryClient.invalidateQueries({
          queryKey: sessionFileKeys.list(sessionId),
        });
      }
    },
    [
      branchId,
      clearReconcileTimer,
      currentRunId,
      flushReconcile,
      invalidateRunQueries,
      invalidateSubRunQueries,
      queryClient,
      sessionId,
    ],
  );

  const refreshReasoning = useCallback((runId: string) => {
    void queryClient.invalidateQueries({ queryKey: chatKeys.reasoning(sessionId, runId) });
  }, [queryClient, sessionId]);

  const stream = useRunStream({
    onReasoningChanged: refreshReasoning,
    onReconcile: scheduleReconcile,
    onSnapshot: handleStreamSnapshot,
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
  const streamEvents = streamMatchesRun
    ? stream.state.events
    : EMPTY_RUN_EVENTS;
  const streamWorkflowNodeSteps = streamMatchesRun
    ? stream.state.workflowNodeSteps
    : EMPTY_WORKFLOW_NODE_STEPS;
  const streamMessages = streamMatchesRun
    ? stream.state.messages
    : EMPTY_RUN_STREAM_MESSAGES;
  const streamAssistantMessageId = streamMatchesRun
    ? stream.state.assistantMessageId
    : null;
  const streamReportMessageId = streamMatchesRun
    ? stream.state.reportMessageId
    : null;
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
  const isWaitingSubagents = status === "waiting_for_subagents";

  const subagentTasks = useMemo(
    () =>
      run?.subagent_tasks ??
      (streamMatchesRun && stream.state.hasSnapshot
        ? stream.state.subagentTasks
        : EMPTY_SUBAGENT_TASKS),
    [
      run?.subagent_tasks,
      stream.state.hasSnapshot,
      stream.state.subagentTasks,
      streamMatchesRun,
    ],
  );
  const hasActiveSubagentTasks = useMemo(
    () => subagentTasks.some((task) => isActiveRunStatus(task.status)),
    [subagentTasks],
  );

  // 主 Run 进入终态（如手动取消时父 Run 立即 cancelled，但运行中的子 Run 仍为 cancelling 等待协作退出）后，
  // 父 SSE 已关闭且不会再推送子任务状态事件；此时有界轮询父 Run 缓存直至所有子任务收敛至终态。
  useEffect(() => {
    if (
      !currentRunId ||
      !isTerminalRunStatus(status) ||
      !hasActiveSubagentTasks
    ) {
      return;
    }
    let attempts = 0;
    const timer = window.setInterval(() => {
      attempts += 1;
      void queryClient.invalidateQueries({
        queryKey: chatKeys.run(sessionId, currentRunId),
      });
      void queryClient.invalidateQueries({
        queryKey: chatKeys.latestRun(sessionId, branchId),
      });
      if (attempts >= MAX_TERMINAL_SUBAGENT_POLL_ATTEMPTS) {
        window.clearInterval(timer);
      }
    }, TERMINAL_SUBAGENT_POLL_INTERVAL_MS);
    return () => {
      window.clearInterval(timer);
    };
  }, [branchId, currentRunId, hasActiveSubagentTasks, queryClient, sessionId, status]);
  const pendingSubagentInputs = useMemo(
    () =>
      run?.pending_subagent_inputs ??
      (streamMatchesRun && stream.state.hasSnapshot
        ? stream.state.pendingSubagentInputs
        : EMPTY_PENDING_SUBAGENT_INPUTS),
    [
      run?.pending_subagent_inputs,
      stream.state.hasSnapshot,
      stream.state.pendingSubagentInputs,
      streamMatchesRun,
    ],
  );
  const pendingSubagentApprovals = useMemo(
    () =>
      run?.pending_subagent_approvals ??
      (streamMatchesRun && stream.state.hasSnapshot
        ? stream.state.pendingSubagentApprovals
        : EMPTY_PENDING_SUBAGENT_APPROVALS),
    [
      run?.pending_subagent_approvals,
      stream.state.hasSnapshot,
      stream.state.pendingSubagentApprovals,
      streamMatchesRun,
    ],
  );

  const subagentDockGroups = useMemo<InteractionDockGroup[]>(() => {
    const groupMap = new Map<
      string,
      {
        interactions: RunPendingInteraction[];
        subRunId: string;
        subagentName: string;
        taskIndex: number;
        taskSummary: string;
      }
    >();
    const taskIndexByRunId = new Map<string, number>();
    for (const task of subagentTasks) {
      taskIndexByRunId.set(task.sub_run_id, task.task_index);
    }
    const ensureGroup = (
      subRunId: string,
      subagentName: string,
      taskSummary: string,
      taskIndex?: number,
    ) => {
      let group = groupMap.get(subRunId);
      if (!group) {
        group = {
          interactions: [],
          subRunId,
          subagentName,
          taskIndex: taskIndex ?? taskIndexByRunId.get(subRunId) ?? 0,
          taskSummary,
        };
        groupMap.set(subRunId, group);
      }
      return group;
    };

    for (const task of subagentTasks) {
      if (task.pending_interactions && task.pending_interactions.length > 0) {
        const group = ensureGroup(
          task.sub_run_id,
          task.subagent_name,
          task.task_summary,
          task.task_index,
        );
        for (const interaction of task.pending_interactions) {
          if (!group.interactions.some((existing) => existing.id === interaction.id)) {
            group.interactions.push(interaction);
          }
        }
      }
    }

    for (const approval of pendingSubagentApprovals) {
      const group = ensureGroup(
        approval.sub_run_id,
        approval.subagent_name,
        approval.task_summary,
        approval.task_index,
      );
      if (
        !group.interactions.some(
          (existing) =>
            existing.type === "tool_approval" &&
            existing.approval_payload?.call_id === approval.call_id,
        )
      ) {
        group.interactions.push({
          id: approval.call_id,
          type: "tool_approval",
          protocol_tool_call_id: null,
          tool_name: approval.function_name,
          approval_payload: {
            approval_requested_at: approval.approval_requested_at,
            approval_summary: approval.approval_summary,
            batch_message_id: approval.batch_message_id,
            call_id: approval.call_id,
            display_name: approval.display_name,
            formatted_arguments: approval.formatted_arguments,
            function_name: approval.function_name,
            hidden_argument_count: approval.hidden_argument_count,
            ordinal: approval.ordinal,
            safe_sandbox_projection: approval.safe_sandbox_projection ?? null,
            safe_skill_projection: approval.safe_skill_projection,
            tool_kind: approval.tool_kind,
          },
          input_payload: null,
        });
      }
    }

    for (const input of pendingSubagentInputs) {
      const group = ensureGroup(
        input.sub_run_id,
        input.subagent_name,
        input.task_summary,
        input.task_index,
      );
      if (
        !group.interactions.some(
          (existing) =>
            existing.type === "user_input" &&
            existing.input_payload?.input_request_id === input.input_request_id,
        )
      ) {
        group.interactions.push({
          id: input.input_request_id,
          type: "user_input",
          protocol_tool_call_id: null,
          tool_name: "request_user_input",
          approval_payload: null,
          input_payload: {
            allow_multiple: Boolean(input.allow_multiple),
            created_at: input.created_at,
            input_request_id: input.input_request_id,
            options: input.options ?? [],
            question_message_id: input.question_message_id,
            question_text: input.question_text,
          },
        });
      }
    }

    return Array.from(groupMap.values())
      .filter((group) => group.interactions.length > 0)
      .sort((a, b) => a.taskIndex - b.taskIndex)
      .map((group) => ({
        error: null,
        interactions: group.interactions,
        runId: group.subRunId,
        sourceKind: "subagent" as const,
        subagentName: group.subagentName,
        subagentTaskSummary: group.taskSummary,
        submitting: false,
        taskIndex: group.taskIndex > 0 ? group.taskIndex : undefined,
      }));
  }, [pendingSubagentApprovals, pendingSubagentInputs, subagentTasks]);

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
  const hasPendingSubagentApprovals = pendingSubagentApprovals.length > 0;
  const hasPendingSubagentInputs = pendingSubagentInputs.length > 0;
  const hasMainPendingApprovals = Boolean(
    run?.pending_interactions?.some((item) => item.type === "tool_approval") ||
      (run?.pending_approvals?.length ?? 0) > 0,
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
    if (
      (status === "waiting_for_user_action" && hasMainPendingApprovals) ||
      hasPendingSubagentApprovals
    ) {
      phase = "waiting_approval";
      message = "等待工具审批，请确认操作";
    } else if (
      status === "waiting_for_user_action" ||
      hasPendingSubagentInputs
    ) {
      phase = "waiting_input";
      message = "等待补充信息，请回复后继续";
    } else if (
      status === "queued" ||
      status === "running" ||
      status === "waiting_for_subagents"
    ) {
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
  }, [
    currentRunId,
    hasMainPendingApprovals,
    hasPendingSubagentApprovals,
    hasPendingSubagentInputs,
    status,
  ]);

  // 后端 RunStreamService 固定先 yield 终态 run_event 再 yield 自包含终态 snapshot；
  // 提前收敛为单一布尔值，避免非等待态下 connection 从 open -> closed 引发终态 effect 重复执行。
  const awaitingTerminalSnapshot = Boolean(
    currentRunId &&
      status &&
      isTerminalRunStatus(status) &&
      streamMatchesRun &&
      !stream.state.terminalSnapshotReceived &&
      stream.state.connection === "open" &&
      !isTerminalRunStatus(run?.status),
  );

  // 终态收敛与单次有界兜底：
  // 1) 若仅收到终态 run_event 预告且 SSE 仍打开、REST 尚未独立确认终态，暂缓关流等待下一帧自包含终态 snapshot；
  // 2) 自包含终态快照已在 handleStreamSnapshot 内联落盘并标记 settled，此处直接跳过 HTTP 拉取；
  // 3) 普通无报告 failed 与 cancelled 保留瞬时未完成文本，不发起 /events 或 /messages 查询；
  // 4) 仅在 >512KB 裁剪、无 snapshot 断流或缓存缺口时执行单次有界 GET /messages?limit=20；
  //    未命中时保留 transientText 并暴露 not_found 手动重试入口，绝不陷入多页翻页循环。
  useEffect(() => {
    if (!currentRunId || !status || !isTerminalRunStatus(status)) {
      return;
    }
    const terminalRunId = currentRunId;
    const terminalStatus = status;

    if (awaitingTerminalSnapshot) {
      const graceTimer = window.setTimeout(() => {
        closeStreamTerminal(terminalRunId, terminalStatus);
      }, TERMINAL_SNAPSHOT_GRACE_MS);
      return () => {
        window.clearTimeout(graceTimer);
      };
    }

    closeStreamTerminal(terminalRunId, terminalStatus);
    if (reconcileTimerRef.current !== null) {
      clearReconcileTimer();
      invalidateRunQueries({ includeMessages: false });
    }
    // 刷新和终态恢复都重新读取服务端文件发布记录，确保产物立即同步至文件抽屉与附件菜单。
    void queryClient.invalidateQueries({
      queryKey: sessionFileKeys.list(sessionId),
    });
    // 取消终态没有权威回答；旧工具/文件交付消息不能用于清除临时文本。
    if (terminalStatus === "cancelled") {
      return;
    }
    const projectedReportMessageId =
      terminalStatus === "failed"
        ? (run?.response_message_id ??
          streamReportMessageId ??
          failedEventReportMessageId(streamEvents, terminalRunId))
        : null;
    // 普通失败无安全停止报告时保留未完成草稿提示，不再扫描 /events 或 /messages。
    if (terminalStatus === "failed" && !projectedReportMessageId) {
      return;
    }

    const terminalKey = `${terminalRunId}:${terminalStatus}`;
    if (settledTerminalRunsRef.current.has(terminalKey)) {
      setTerminalMessageFailure((prev) =>
        prev?.runId === terminalRunId ? null : prev,
      );
      return;
    }

    const projectedAssistantMessageId =
      terminalStatus === "completed"
        ? (run?.assistant_message_id ??
          streamAssistantMessageId ??
          completedEventAssistantMessageId(streamEvents, terminalRunId))
        : null;
    const matcher: TerminalTargetMatcher = {
      assistantMessageId: projectedAssistantMessageId,
      reportMessageId: projectedReportMessageId,
      runId: terminalRunId,
      status: terminalStatus,
      triggerMessageId: run?.trigger_message_id ?? null,
    };

    const cachedMessages = flattenCachedMessages(
      (messagesData as MessageInfiniteData | undefined) ??
        queryClient.getQueryData<MessageInfiniteData>(
          chatKeys.messages(sessionId, branchId),
        ),
    );
    const hasExactTargetId = Boolean(
      terminalStatus === "completed"
        ? projectedAssistantMessageId
        : projectedReportMessageId,
    );
    const wasObservedLive =
      observedActiveRunIdsRef.current.has(terminalRunId) || streamMatchesRun;
    const cachedHasTarget =
      hasTerminalTargetMessage(cachedMessages, matcher) ||
      (!wasObservedLive &&
        !transientTextRef.current &&
        Boolean(projectedAssistantMessageId) &&
        cachedMessages.some(
          (message) => message.id === projectedAssistantMessageId,
        ));

    // 已明确知道权威消息 ID、当前消息缓存已命中且快照未出现不可解析消息时，直接收敛零额外请求。
    if (
      hasExactTargetId &&
      cachedHasTarget &&
      !unparseableTerminalRunsRef.current.has(terminalKey)
    ) {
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
      // 切换会话或后台刷新消息期间等待拉取完成，避免基于旧缓存误报 not_found
      if (messagesPending || messagesFetching) {
        return;
      }
      if (cachedHasTarget) {
        settledTerminalRunsRef.current.add(terminalKey);
        setTerminalMessageFailure(null);
        settleStreamTerminal(terminalRunId, terminalStatus);
        return;
      }
      if (messagesFetchedAfterMount) {
        if (hasExactTargetId) {
          setTerminalMessageFailure({
            kind: "not_found",
            runId: terminalRunId,
          });
        } else {
          settledTerminalRunsRef.current.add(terminalKey);
        }
        void queryClient.invalidateQueries({
          queryKey: chatKeys.messages(sessionId, branchId),
          refetchType: "none",
        });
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
        unparseableTerminalRunsRef.current.delete(terminalKey);
        if (result.targetFound) {
          settledTerminalRunsRef.current.add(terminalKey);
          setTerminalMessageFailure(null);
          settleStreamTerminal(terminalRunId, terminalStatus);
          return;
        }
        // 单次有界兜底未命中目标消息：保留 transientText，暴露 not_found 提示与手动重试入口，绝不自动翻页循环。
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
      // 若在途兜底因 StrictMode 双挂载或依赖重跑被提前取消，回滚登记确保后续挂载可正常完成单次兜底。
      if (
        !completed &&
        attemptedFallbacks.get(terminalKey) === terminalMessageRetry
      ) {
        attemptedFallbacks.delete(terminalKey);
      }
    };
  }, [
    awaitingTerminalSnapshot,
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
    run?.assistant_message_id,
    run?.response_message_id,
    run?.trigger_message_id,
    sessionId,
    settleStreamTerminal,
    status,
    streamAssistantMessageId,
    streamEvents,
    streamMatchesRun,
    streamReportMessageId,
    terminalMessageRetry,
  ]);

  // 切换会话时清空上一个会话残留的终态消息失败提示
  useEffect(() => {
    setTerminalMessageFailure(null);
  }, [sessionId]);

  const messages = useMemo(
    () =>
      mergeConversationMessages(
        messagesQuery.data?.pages ?? EMPTY_MESSAGE_PAGES,
        currentRunId,
        streamMessages,
      ),
    [
      currentRunId,
      messagesQuery.data?.pages,
      streamMessages,
    ],
  );

  const questionText = useMemo(() => {
    const fromInteraction = run?.pending_interactions?.find(
      (item) => item.type === "user_input" && item.input_payload,
    )?.input_payload?.question_text;
    if (fromInteraction) {
      return fromInteraction;
    }
    const questionMessageId = run?.pending_input?.question_message_id;
    return questionMessageId
      ? findQuestionText(messages, questionMessageId)
      : null;
  }, [messages, run?.pending_input?.question_message_id, run?.pending_interactions]);

  const mainPendingInteractions = useMemo<RunPendingInteraction[]>(() => {
    if (!isWaitingUserAction || !run) {
      return [];
    }
    if (run.pending_interactions && run.pending_interactions.length > 0) {
      return run.pending_interactions;
    }
    const synthesized: RunPendingInteraction[] = [];
    for (const approval of run.pending_approvals ?? []) {
      synthesized.push({
        id: approval.call_id,
        type: "tool_approval",
        protocol_tool_call_id: null,
        tool_name: approval.function_name,
        approval_payload: approval,
        input_payload: null,
      });
    }
    if (run.pending_input) {
      synthesized.push({
        id: run.pending_input.id,
        type: "user_input",
        protocol_tool_call_id: null,
        tool_name: "request_user_input",
        approval_payload: null,
        input_payload: {
          allow_multiple: false,
          created_at: run.pending_input.created_at,
          input_request_id: run.pending_input.id,
          options: [],
          question_message_id: run.pending_input.question_message_id,
          question_text: questionText ?? "",
        },
      });
    }
    return synthesized;
  }, [isWaitingUserAction, questionText, run]);

  const hasMainPendingInteractions =
    isWaitingUserAction && mainPendingInteractions.length > 0;
  const hasPendingInteractions =
    hasMainPendingInteractions || subagentDockGroups.length > 0;

  const commands = useSessionChatCommands({
    branchId,
    currentRunId,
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
    for (const group of subagentDockGroups) {
      groups.push({
        ...group,
        error: commands.subagentInteractionsErrors[group.runId] ?? null,
        submitting: commands.busySubagentRunIds.has(group.runId),
      });
    }
    return groups;
  }, [
    commands.busySubagentRunIds,
    commands.commandPending,
    commands.mainInteractionsError,
    commands.subagentInteractionsErrors,
    commands.submittingMainInteractions,
    hasMainPendingInteractions,
    mainPendingInteractions,
    run,
    subagentDockGroups,
  ]);

  const streamNotice = streamMatchesRun ? stream.state.notice : null;
  const transientUnfinished =
    Boolean(transientText) && (status === "failed" || status === "cancelled");
  const currentRunModelLabel =
    run?.model_snapshot?.scenario_label?.trim() ||
    run?.model_snapshot?.name?.trim() ||
    null;

  const selectBranchRun = useCallback((runId: string | null) => {
    setSelectedRunId(runId);
    setTerminalMessageFailure(null);
  }, []);

  return {
    ...commands,
    currentRunId,
    currentRunModelLabel,
    focusedDockRunId,
    handleLoadMoreMessages,
    handleRetryMessages,
    hasPendingInteractions,
    interactionDockGroups,
    isActive,
    isLatestRun,
    isWaitingSubagents,
    isWaitingUserAction,
    latestRunsIsError,
    liveAnnouncement,
    mainPendingInteractions,
    messages,
    messagesQuery,
    pendingSubagentApprovals,
    pendingSubagentInputs,
    questionText,
    refetchLatestRuns,
    refetchRunDetails,
    retryTerminalReconcile,
    run,
    runDetailsIsError,
    selectBranchRun,
    setFocusedDockRunId,
    status,
    streamEvents,
    streamNotice,
    streamWorkflowNodeSteps,
    subagentTasks,
    terminalMessageFailure,
    get liveReasoning() {
      return stream.reasoning;
    },
    transientText,
    transientUnfinished,
  };
}
