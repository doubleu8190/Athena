import {
  useCallback,
  useEffect,
  useMemo,
  useReducer,
  useRef,
  useState,
  type Dispatch,
  type RefObject,
} from "react";

import {
  connectEventStream,
  type ConnectEventStreamOptions,
  type EventStreamConnection,
  type SseFetch,
  type SseMessage,
} from "../../shared/api/sse";
import { runStreamUrl } from "./api";
import {
  appendLiveReasoningDeltas,
  clearLiveReasoning,
  filterSavedLiveReasoning,
  getLiveReasoningRounds,
} from "./liveReasoningStore";
import {
  isTerminalRunStatus,
  type ReasoningRound,
  type RunEvent,
  type RunSnapshotPayload,
  type RunStatus,
} from "./model";
import {
  INITIAL_RUN_STREAM_STATE,
  runStreamMode,
  runStreamReducer,
  type RunStreamAction,
  type RunStreamState,
} from "./runStream";
import {
  isRecord,
  parseEventData,
  parseRunEvent,
  parseSnapshotPayload,
} from "./sseParsers";

export type RunStreamConnector = (
  url: string,
  options: ConnectEventStreamOptions,
) => EventStreamConnection;

export interface RunStreamReconcileContext {
  eventType?: RunEvent["type"];
  forceMessages?: boolean;
  subRunId?: string;
}

interface UseRunStreamOptions {
  enabled?: boolean;
  /** 可选自定义 fetch，供单测或特殊环境注入。 */
  fetch?: SseFetch;
  onReconcile?: (context?: RunStreamReconcileContext) => void;
  onSnapshot?: (snapshot: RunSnapshotPayload) => void;
  onReasoningChanged?: (runId: string) => void;
  runId: string | null;
  sessionId: string;
  status: RunStatus | null;
  /** 可选自定义 SSE 连接器工厂，默认使用基于 fetch + eventsource-parser 的 connectEventStream。 */
  streamConnector?: RunStreamConnector;
}

interface UseRunStreamResult {
  closeTerminal: (runId: string, status: RunStatus) => void;
  /** 当前活跃 SSE 连接句柄（只读观测使用）。 */
  connection: EventStreamConnection | null;
  /** 最近一次 SSE 心跳时间戳（仅保活观测使用，存放在 ref 避免每 15s 触发整页重渲染）。 */
  lastHeartbeatAtRef: RefObject<string | null>;
  settleTerminal: (runId: string, status: RunStatus) => void;
  state: RunStreamState;
  reasoning: readonly ReasoningRound[];
  syncStatus: (runId: string, status: RunStatus) => void;
}

const SUPPORTED_RUN_STREAM_EVENTS = new Set([
  "snapshot",
  "stream_resumed",
  "bootstrap_complete",
  "text_delta",
  "reasoning_delta",
  "run_event",
  "heartbeat",
  "stream_interrupted",
  "run_completed",
  "run_failed",
  "run_cancelled",
  "run_waiting_for_user_action",
  "superstep_completed",
  "node_started",
  "node_completed",
  "node_interrupted",
  "node_failed",
  "tool_started",
  "tool_completed",
  "interrupt_raised",
  "interrupt_resolved",
  "lease_switched",
]);

const GRAPH_TERMINAL_EVENTS: Record<string, RunStatus> = {
  run_completed: "completed",
  run_failed: "failed",
  run_cancelled: "cancelled",
};

function buildSyntheticGraphSnapshot(status: RunStatus): RunSnapshotPayload {
  return {
    assistant_message_id: null,
    event_sequence: 0,
    events: [],
    events_after_sequence: null,
    events_complete: true,
    messages: [],
    messages_before_sequence: null,
    messages_complete: false,
    response_message_id: null,
    snapshot_mode: "reconcile",
    status,
  };
}

const GRAPH_RECONCILE_EVENTS = new Set([
  "superstep_completed",
  "tool_started",
  "tool_completed",
  "interrupt_raised",
  "interrupt_resolved",
]);

const WORKFLOW_NODE_EVENTS = new Set<
  "node_started" | "node_completed" | "node_interrupted" | "node_failed"
>([
  "node_started",
  "node_completed",
  "node_interrupted",
  "node_failed",
]);

export function appendStreamCursorParam(
  url: string,
  cursor: string | null | undefined,
): string {
  if (!cursor || !cursor.trim()) {
    return url;
  }
  const hashIndex = url.indexOf("#");
  const baseWithQuery = hashIndex >= 0 ? url.slice(0, hashIndex) : url;
  const hash = hashIndex >= 0 ? url.slice(hashIndex) : "";
  const queryIndex = baseWithQuery.indexOf("?");
  const base = queryIndex >= 0 ? baseWithQuery.slice(0, queryIndex) : baseWithQuery;
  const params = new URLSearchParams(
    queryIndex >= 0 ? baseWithQuery.slice(queryIndex + 1) : "",
  );
  params.set("after_cursor", cursor.trim());
  const query = params.toString();
  return `${base}${query ? `?${query}` : ""}${hash}`;
}

export const REASONING_FLUSH_INTERVAL_MS = 80;

type WireEventOutcome =
  | { kind: "snapshot_waiting" }
  | { kind: "snapshot_terminal" }
  | { kind: "snapshot_live" }
  | {
      eventRunId?: string;
      eventType?: RunEvent["type"];
      kind: "run_event";
      subRunId?: string;
    }
  | { kind: "interrupted" }
  | null;

interface DispatchWireEventHandlers {
  enqueueTextDelta: (
    text: string,
    epoch: number,
    deltaSequence?: number,
    roundNo?: number,
    eventId?: string,
  ) => void;
  flushPendingText: () => void;
  onHeartbeat: (at: string) => void;
  onSnapshot?: (snapshot: RunSnapshotPayload) => void;
  onSnapshotEpoch: (epoch: number, snapshot: RunSnapshotPayload) => boolean;
  runId: string;
  currentEpoch: number | null;
}

function dispatchWireEvent(
  eventName: string,
  data: Record<string, unknown>,
  dispatch: Dispatch<RunStreamAction>,
  handlers: DispatchWireEventHandlers,
  eventId?: string,
): WireEventOutcome {
  const payload = data.payload;
  if (eventName === "snapshot") {
    const epoch = data.execution_epoch;
    if (
      data.run_id !== handlers.runId ||
      typeof epoch !== "number" ||
      !Number.isSafeInteger(epoch) ||
      epoch < 0
    ) {
      return null;
    }
    const snapshot = parseSnapshotPayload(payload);
    if (!snapshot || !handlers.onSnapshotEpoch(epoch, snapshot)) {
      return null;
    }
    handlers.flushPendingText();
    dispatch({ epoch, payload: snapshot, type: "snapshot" });
    handlers.onSnapshot?.(snapshot);
    if (snapshot.status === "waiting_for_user_action") {
      return { kind: "snapshot_waiting" };
    }
    if (
      snapshot.status === "completed" ||
      snapshot.status === "failed" ||
      snapshot.status === "cancelled"
    ) {
      return { kind: "snapshot_terminal" };
    }
    return { kind: "snapshot_live" };
  }
  if (eventName === "text_delta") {
    const epoch = data.execution_epoch;
    const isGraphEnvelope = typeof data.mode === "string";
    const resolvedEpoch =
      typeof epoch === "number" && Number.isSafeInteger(epoch) && epoch >= 0
        ? epoch
        : isGraphEnvelope
          ? (handlers.currentEpoch ?? 1)
          : null;
    const rawText =
      isRecord(payload) && typeof payload.text === "string"
        ? payload.text
        : typeof data.text === "string"
          ? data.text
          : "";
    if (
      data.run_id === handlers.runId &&
      resolvedEpoch !== null &&
      resolvedEpoch === handlers.currentEpoch &&
      rawText
    ) {
      const payloadSeq =
        isRecord(payload) &&
        typeof payload.delta_sequence === "number" &&
        Number.isSafeInteger(payload.delta_sequence) &&
        payload.delta_sequence > 0
          ? payload.delta_sequence
          : undefined;
      const envelopeSeq =
        typeof data.seq === "number" &&
        Number.isSafeInteger(data.seq) &&
        data.seq > 0
          ? data.seq
          : undefined;
      const deltaSeq = payloadSeq ?? envelopeSeq;
      const roundNo =
        isRecord(payload) &&
        typeof payload.round_no === "number" &&
        Number.isSafeInteger(payload.round_no) &&
        payload.round_no > 0
          ? payload.round_no
          : typeof data.superstep === "number" &&
              Number.isSafeInteger(data.superstep) &&
              data.superstep >= 0
            ? data.superstep + 1
            : undefined;
      handlers.enqueueTextDelta(rawText, resolvedEpoch, deltaSeq, roundNo, eventId);
    }
    return null;
  }
  if (eventName === "stream_interrupted") {
    // 断流提示前先刷出已收到的增量文本，防止最后一帧草稿滞留在缓冲中丢失。
    handlers.flushPendingText();
    dispatch({
      reason:
        isRecord(payload) && typeof payload.reason === "string"
          ? payload.reason
          : "stream_gap",
      type: "stream_interrupted",
    });
    return { kind: "interrupted" };
  }
  if (eventName === "heartbeat") {
    // 心跳仅做保活记录，写入 ref 而不派发 React state，消除每 15s 一次的整页重渲染。
    handlers.onHeartbeat(
      isRecord(payload) && typeof payload.at === "string"
        ? payload.at
        : new Date().toISOString(),
    );
    return null;
  }
  if (eventName === "run_event" && isRecord(payload)) {
    const event = parseRunEvent(payload.event);
    // 持久事件（尤其是终态/等待态）前先同步 flush 文本缓冲，严格维持事件顺序。
    handlers.flushPendingText();
    if (event) {
      dispatch({ event, type: "run_event" });
    }
    const rawSubRunId =
      event?.type === "subagent_status_changed" && typeof event.payload.sub_run_id === "string"
        ? event.payload.sub_run_id.trim()
        : "";
    const subRunId =
      rawSubRunId.length > 0 ? rawSubRunId : undefined;
    return {
      eventRunId: event?.run_id,
      eventType: event?.type,
      kind: "run_event",
      subRunId,
    };
  }
  return null;
}

export function useRunStream({
  enabled = true,
  fetch: customFetch,
  onReconcile,
  onSnapshot,
  onReasoningChanged,
  runId,
  sessionId,
  status,
  streamConnector = connectEventStream,
}: UseRunStreamOptions): UseRunStreamResult {
  const [state, dispatch] = useReducer(
    runStreamReducer,
    INITIAL_RUN_STREAM_STATE,
  );
  const reasoningChangedRef = useRef(onReasoningChanged);
  useEffect(() => {
    reasoningChangedRef.current = onReasoningChanged;
  }, [onReasoningChanged]);

  const [reconnectGeneration, setReconnectGeneration] = useState(0);
  const connectionRef = useRef<EventStreamConnection | null>(null);
  const reconcileRef = useRef(onReconcile);
  const snapshotRef = useRef(onSnapshot);
  // 缓存最新 status 供建连初始化读取，避免 queued -> running 等正常流转触发 SSE 断流重连。
  const statusRef = useRef(status);
  // 同步记录最新 runId 与挂载状态，便于连接清理时精确区分「同 Run 终态收尾」与「切 Run / 卸载」。
  const latestRunIdRef = useRef(runId);
  latestRunIdRef.current = runId;
  const activeRunIdRef = useRef<string | null>(null);
  // 权威 SSE snapshot 确认的执行代次跨连接重建保留；delta 不能推进此值。
  const executionEpochRef = useRef<{ epoch: number | null; runId: string | null }>({
    epoch: null,
    runId: null,
  });
  const mountedRef = useRef(true);
  const lastHeartbeatAtRef = useRef<string | null>(null);
  // 同帧高频 text_delta 合批缓冲：同一渲染帧内多次增量仅合并为 1 次 dispatch。
  const pendingTextRef = useRef("");
  const pendingTextEpochRef = useRef<number | null>(null);
  const pendingDeltaSeqRef = useRef<number | undefined>(undefined);
  const pendingRoundNoRef = useRef<number | undefined>(undefined);
  const pendingCursorRef = useRef<string | null>(null);
  const inBootstrapRef = useRef(false);
  const lastAppliedDeltaSeqRef = useRef(0);
  const lastConfirmedEventIdRef = useRef<{ runId: string | null; id: string | null }>({
    id: null,
    runId: null,
  });
  const handledWaitingEpochRef = useRef<{ runId: string | null; epoch: number | null }>({
    epoch: null,
    runId: null,
  });
  const savedReasoningRoundsRef = useRef<Set<number>>(new Set());
  const textFlushHandleRef = useRef<{
    id: number;
    kind: "raf" | "timeout";
  } | null>(null);
  const mode = runStreamMode(status);
  // 仅当同一 Run 已收到终态权威 snapshot，或流在终态下已关闭/出错时才阻断/断开 SSE；
  // 若仅由终态 run_event 预告终态且连接仍打开，必须保持连接接收服务端下一帧发出的自包含终态 snapshot。
  const alreadyTerminalInStream =
    Boolean(runId) &&
    state.runId === runId &&
    isTerminalRunStatus(state.status) &&
    (state.terminalSnapshotReceived ||
      state.connection === "closed" ||
      state.connection === "error");
  // 等待和终态由查询/快照承载；同一 Run 已在实时流中终态收尾后，禁止迟到的非终态查询重新拉起 SSE 并覆盖终态。
  const shouldConnect = Boolean(
    enabled && runId && mode === "live" && !alreadyTerminalInStream,
  );
  const streamUrl = useMemo(
    () => (runId ? runStreamUrl(sessionId, runId) : ""),
    [runId, sessionId],
  );

  // 声明在连接 effect 之前：卸载时先置 mountedRef = false，确保连接清理走丢弃缓冲路径而非派发更新。
  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  useEffect(
    () => () => {
      if (runId) {
        clearLiveReasoning(sessionId, runId);
      }
    },
    [runId, sessionId],
  );

  useEffect(() => {
    reconcileRef.current = onReconcile;
  }, [onReconcile]);

  useEffect(() => {
    snapshotRef.current = onSnapshot;
  }, [onSnapshot]);

  useEffect(() => {
    statusRef.current = status;
  }, [status]);

  const cancelScheduledTextFlush = useCallback(() => {
    const handle = textFlushHandleRef.current;
    if (!handle) {
      return;
    }
    textFlushHandleRef.current = null;
    if (
      handle.kind === "raf" &&
      typeof window !== "undefined" &&
      typeof window.cancelAnimationFrame === "function"
    ) {
      window.cancelAnimationFrame(handle.id);
      return;
    }
    globalThis.clearTimeout(handle.id);
  }, []);

  const discardPendingText = useCallback(() => {
    cancelScheduledTextFlush();
    pendingTextRef.current = "";
    pendingTextEpochRef.current = null;
    pendingDeltaSeqRef.current = undefined;
    pendingRoundNoRef.current = undefined;
    pendingCursorRef.current = null;
  }, [cancelScheduledTextFlush]);

  const flushPendingText = useCallback(() => {
    cancelScheduledTextFlush();
    const buffered = pendingTextRef.current;
    const epoch = pendingTextEpochRef.current;
    const deltaSeq = pendingDeltaSeqRef.current;
    const roundNo = pendingRoundNoRef.current;
    const cursor = pendingCursorRef.current;
    const confirmedEpoch = executionEpochRef.current;
    if (!buffered) {
      return;
    }
    pendingTextRef.current = "";
    pendingTextEpochRef.current = null;
    pendingDeltaSeqRef.current = undefined;
    pendingRoundNoRef.current = undefined;
    pendingCursorRef.current = null;
    if (epoch !== null && confirmedEpoch.epoch === epoch) {
      dispatch({
        deltaSequence: deltaSeq,
        epoch,
        roundNo,
        text: buffered,
        type: "text_delta",
      });
      if (!inBootstrapRef.current && cursor) {
        connectionRef.current?.confirmEventId(cursor);
      }
    }
  }, [cancelScheduledTextFlush]);

  const enqueueTextDelta = useCallback((
    text: string,
    epoch: number,
    deltaSequence?: number,
    roundNo?: number,
    eventId?: string,
  ) => {
    if (executionEpochRef.current.epoch !== epoch) return;
    if (
      deltaSequence !== undefined &&
      deltaSequence > 0 &&
      deltaSequence <= lastAppliedDeltaSeqRef.current
    ) {
      return;
    }
    if (deltaSequence !== undefined && deltaSequence > 0) {
      lastAppliedDeltaSeqRef.current = deltaSequence;
    }
    if (pendingTextEpochRef.current !== null && pendingTextEpochRef.current !== epoch) {
      discardPendingText();
    }
    pendingTextEpochRef.current = epoch;
    pendingTextRef.current += text;
    if (deltaSequence !== undefined) {
      pendingDeltaSeqRef.current = deltaSequence;
    }
    if (roundNo !== undefined) {
      pendingRoundNoRef.current = roundNo;
    }
    if (eventId) {
      pendingCursorRef.current = eventId;
    }
    if (textFlushHandleRef.current !== null) {
      return;
    }
    const flushFrame = () => {
      textFlushHandleRef.current = null;
      const buffered = pendingTextRef.current;
      const bufferedEpoch = pendingTextEpochRef.current;
      const bufferedDeltaSeq = pendingDeltaSeqRef.current;
      const bufferedRoundNo = pendingRoundNoRef.current;
      const bufferedCursor = pendingCursorRef.current;
      const confirmedEpoch = executionEpochRef.current;
      if (!buffered) {
        return;
      }
      pendingTextRef.current = "";
      pendingTextEpochRef.current = null;
      pendingDeltaSeqRef.current = undefined;
      pendingRoundNoRef.current = undefined;
      pendingCursorRef.current = null;
      if (bufferedEpoch !== null && confirmedEpoch.epoch === bufferedEpoch) {
        dispatch({
          deltaSequence: bufferedDeltaSeq,
          epoch: bufferedEpoch,
          roundNo: bufferedRoundNo,
          text: buffered,
          type: "text_delta",
        });
        if (!inBootstrapRef.current && bufferedCursor) {
          connectionRef.current?.confirmEventId(bufferedCursor);
        }
      }
    };
    if (
      typeof window !== "undefined" &&
      typeof window.requestAnimationFrame === "function"
    ) {
      const id = window.requestAnimationFrame(flushFrame);
      textFlushHandleRef.current = { id, kind: "raf" };
      return;
    }
    // 非浏览器或无 rAF 环境回退至 16ms 定时合批。
    const id = globalThis.setTimeout(flushFrame, 16) as unknown as number;
    textFlushHandleRef.current = { id, kind: "timeout" };
  }, [discardPendingText]);

  const syncStatus = useCallback(
    (targetRunId: string, nextStatus: RunStatus) => {
      if (activeRunIdRef.current !== targetRunId) {
        discardPendingText();
      } else if (isTerminalRunStatus(nextStatus)) {
        flushPendingText();
      }
      activeRunIdRef.current = targetRunId;
      dispatch({
        runId: targetRunId,
        status: nextStatus,
        type: "sync_status",
      });
    },
    [discardPendingText, flushPendingText],
  );

  const closeTerminal = useCallback(
    (targetRunId: string, nextStatus: RunStatus) => {
      // 查询确认同一 Run 进入终态时，先同步刷出最后一帧缓冲草稿，避免对账完成前丢失未落盘文本。
      if (activeRunIdRef.current === targetRunId) {
        flushPendingText();
      } else {
        discardPendingText();
      }
      if (connectionRef.current) {
        connectionRef.current.close();
        connectionRef.current = null;
      }
      clearLiveReasoning(sessionId, targetRunId);
      dispatch({
        runId: targetRunId,
        status: nextStatus,
        type: "query_terminal",
      });
    },
    [discardPendingText, flushPendingText, sessionId],
  );

  const settleTerminal = useCallback(
    (targetRunId: string, nextStatus: RunStatus) => {
      // 终态权威消息已对账收敛，立刻清理任何残留文本缓冲与挂起帧，避免延迟回写旧草稿。
      if (activeRunIdRef.current === targetRunId) {
        discardPendingText();
      }
      clearLiveReasoning(sessionId, targetRunId);
      dispatch({
        runId: targetRunId,
        status: nextStatus,
        type: "settle_terminal",
      });
    },
    [discardPendingText, sessionId],
  );

  useEffect(() => {
    if (!runId || !status || !isTerminalRunStatus(status)) {
      return;
    }
    // 查询已确认终态时先停止实时流；临时文本等待持久消息对账成功后再收敛。
    closeTerminal(runId, status);
  }, [closeTerminal, runId, status]);

  useEffect(() => {
    if (!shouldConnect || !runId) {
      return;
    }

    if (activeRunIdRef.current !== runId) {
      discardPendingText();
      lastHeartbeatAtRef.current = null;
    }
    if (executionEpochRef.current.runId !== runId) {
      executionEpochRef.current = { runId, epoch: null };
      lastConfirmedEventIdRef.current = { runId, id: null };
      handledWaitingEpochRef.current = { runId, epoch: null };
      clearLiveReasoning(sessionId, runId);
    }
    activeRunIdRef.current = runId;
    dispatch({ runId, status: statusRef.current, type: "start" });

    let acceptEvents = true;
    let snapshotReceived = false;
    let terminalEventSeen = false;
    let connection: EventStreamConnection | null = null;
    const confirmCursor = (eventId: string | null | undefined) => {
      if (eventId === null) {
        lastConfirmedEventIdRef.current = { runId, id: null };
        connection?.confirmEventId(null);
        return;
      }
      if (eventId && eventId.trim()) {
        lastConfirmedEventIdRef.current = { runId, id: eventId };
        connection?.confirmEventId(eventId);
      }
    };
    const effectiveStreamUrl =
      lastConfirmedEventIdRef.current.runId === runId &&
      lastConfirmedEventIdRef.current.id
        ? appendStreamCursorParam(streamUrl, lastConfirmedEventIdRef.current.id)
        : streamUrl;

    let reasoningEpoch = executionEpochRef.current.epoch;
    const pendingReasoning = new Map<number, string>();
    let reasoningTimer: ReturnType<typeof setTimeout> | undefined;
    const flushReasoning = () => {
      clearTimeout(reasoningTimer);
      reasoningTimer = undefined;
      const epoch = reasoningEpoch;
      if (epoch === null || pendingReasoning.size === 0) return;
      const batch = new Map(pendingReasoning);
      pendingReasoning.clear();
      if (
        executionEpochRef.current.runId !== runId ||
        executionEpochRef.current.epoch !== epoch
      ) {
        return;
      }
      appendLiveReasoningDeltas(sessionId, runId, epoch, batch);
    };

    const clearPendingReasoning = () => {
      clearTimeout(reasoningTimer);
      reasoningTimer = undefined;
      pendingReasoning.clear();
    };

    const closeConnection = () => {
      acceptEvents = false;
      clearPendingReasoning();
      cancelScheduledTextFlush();
      connection?.close();
      if (connection && connectionRef.current === connection) {
        connectionRef.current = null;
      }
    };

    const handleEvent = (message: SseMessage) => {
      if (!acceptEvents || !SUPPORTED_RUN_STREAM_EVENTS.has(message.event)) {
        return;
      }
      const data = parseEventData(message.data);
      if (!data) {
        flushPendingText();
        dispatch({ type: "error" });
        return;
      }
      const epoch = data.execution_epoch;
      const isGraphEnvelope = typeof data.mode === "string";
      if (
        isGraphEnvelope &&
        data.run_id === runId &&
        typeof epoch === "number" &&
        Number.isSafeInteger(epoch) &&
        epoch >= 0
      ) {
        const currentEpoch = executionEpochRef.current.epoch;
        if (currentEpoch !== null && epoch < currentEpoch) {
          return;
        }
        if (currentEpoch === null) {
          executionEpochRef.current = { runId, epoch };
          reasoningEpoch = epoch;
          snapshotReceived = true;
          inBootstrapRef.current = false;
          dispatch({ cacheComplete: true, epoch, type: "stream_resumed" });
        } else if (epoch > currentEpoch) {
          discardPendingText();
          clearPendingReasoning();
          clearLiveReasoning(sessionId, runId);
          lastAppliedDeltaSeqRef.current = 0;
          executionEpochRef.current = { runId, epoch };
          reasoningEpoch = epoch;
          dispatch({ cacheComplete: true, epoch, type: "stream_resumed" });
        }
      }
      if (message.event === "lease_switched") {
        return;
      }
      if (message.event in GRAPH_TERMINAL_EVENTS && data.run_id === runId) {
        const terminalStatus = GRAPH_TERMINAL_EVENTS[message.event];
        const effectiveEpoch =
          typeof epoch === "number" && Number.isSafeInteger(epoch) && epoch >= 0
            ? epoch
            : (executionEpochRef.current.epoch ?? 1);
        confirmCursor(message.id);
        flushPendingText();
        clearPendingReasoning();
        clearLiveReasoning(sessionId, runId);
        const syntheticSnapshot = buildSyntheticGraphSnapshot(terminalStatus);
        dispatch({ epoch: effectiveEpoch, payload: syntheticSnapshot, type: "snapshot" });
        snapshotRef.current?.(syntheticSnapshot);
        reasoningChangedRef.current?.(runId);
        closeConnection();
        dispatch({ type: "closed" });
        reconcileRef.current?.({ forceMessages: true });
        return;
      }
      if (message.event === "run_waiting_for_user_action" && data.run_id === runId) {
        const effectiveEpoch =
          typeof epoch === "number" && Number.isSafeInteger(epoch) && epoch >= 0
            ? epoch
            : (executionEpochRef.current.epoch ?? 1);
        if (
          handledWaitingEpochRef.current.runId === runId &&
          handledWaitingEpochRef.current.epoch !== null &&
          effectiveEpoch <= handledWaitingEpochRef.current.epoch
        ) {
          confirmCursor(message.id);
          return;
        }
        handledWaitingEpochRef.current = { runId, epoch: effectiveEpoch };
        confirmCursor(message.id);
        flushPendingText();
        const syntheticSnapshot = buildSyntheticGraphSnapshot("waiting_for_user_action");
        dispatch({ epoch: effectiveEpoch, payload: syntheticSnapshot, type: "snapshot" });
        snapshotRef.current?.(syntheticSnapshot);
        reasoningChangedRef.current?.(runId);
        closeConnection();
        dispatch({ type: "closed" });
        reconcileRef.current?.({ forceMessages: true });
        return;
      }
      if (
        WORKFLOW_NODE_EVENTS.has(
          message.event as
            | "node_started"
            | "node_completed"
            | "node_interrupted"
            | "node_failed",
        ) &&
        data.run_id === runId &&
        typeof data.node_id === "string" &&
        data.node_id.trim().length > 0
      ) {
        const payloadObj = isRecord(data.payload) ? data.payload : {};
        dispatch({
          durationMs:
            typeof payloadObj.duration_ms === "number"
              ? payloadObj.duration_ms
              : undefined,
          errorCode:
            typeof payloadObj.error_code === "string"
              ? payloadObj.error_code
              : undefined,
          eventType: message.event as
            | "node_started"
            | "node_completed"
            | "node_interrupted"
            | "node_failed",
          nodeId: data.node_id.trim(),
          type: "workflow_node_event",
        });
        confirmCursor(message.id);
        return;
      }
      if (GRAPH_RECONCILE_EVENTS.has(message.event) && data.run_id === runId) {
        confirmCursor(message.id);
        reconcileRef.current?.({
          forceMessages: message.event === "superstep_completed",
        });
        return;
      }
      if (message.event === "stream_resumed") {
        if (
          data.run_id === runId &&
          typeof epoch === "number" &&
          Number.isSafeInteger(epoch) &&
          epoch >= 0
        ) {
          inBootstrapRef.current = false;
          snapshotReceived = true;
          executionEpochRef.current = { runId, epoch };
          const cacheComplete = isRecord(data.payload)
            ? data.payload.cache_complete !== false
            : true;
          dispatch({
            cacheComplete,
            epoch,
            type: "stream_resumed",
          });
        }
        return;
      }
      if (message.event === "bootstrap_complete") {
        if (data.run_id === runId) {
          flushPendingText();
          flushReasoning();
          inBootstrapRef.current = false;
          const cacheComplete = isRecord(data.payload)
            ? data.payload.cache_complete !== false
            : true;
          const incompleteReason =
            isRecord(data.payload) && typeof data.payload.incomplete_reason === "string"
              ? data.payload.incomplete_reason
              : null;
          dispatch({
            cacheComplete,
            incompleteReason,
            type: "bootstrap_complete",
          });
          if (cacheComplete && message.id) {
            connection?.confirmEventId(message.id);
          }
        }
        return;
      }
      if (message.event === "reasoning_delta") {
        const resolvedEpoch =
          typeof epoch === "number" && Number.isSafeInteger(epoch) && epoch >= 0
            ? epoch
            : isGraphEnvelope
              ? (executionEpochRef.current.epoch ?? 1)
              : null;
        if (
          data.run_id === runId &&
          resolvedEpoch !== null &&
          resolvedEpoch === executionEpochRef.current.epoch
        ) {
          const payloadObj = isRecord(data.payload) ? data.payload : {};
          const rawRound = payloadObj.round_no;
          const round =
            typeof rawRound === "number" && Number.isSafeInteger(rawRound) && rawRound > 0
              ? rawRound
              : isGraphEnvelope &&
                  typeof data.superstep === "number" &&
                  Number.isSafeInteger(data.superstep) &&
                  data.superstep >= 0
                ? data.superstep + 1
                : isGraphEnvelope
                  ? 1
                  : null;
          const text =
            typeof payloadObj.text === "string"
              ? payloadObj.text
              : typeof data.text === "string"
                ? data.text
                : "";
          const deltaSeq =
            typeof payloadObj.delta_sequence === "number" &&
            Number.isSafeInteger(payloadObj.delta_sequence) &&
            payloadObj.delta_sequence > 0
              ? payloadObj.delta_sequence
              : typeof data.seq === "number" &&
                  Number.isSafeInteger(data.seq) &&
                  data.seq > 0
                ? data.seq
                : undefined;
          if (deltaSeq !== undefined) {
            if (deltaSeq <= lastAppliedDeltaSeqRef.current) {
              return;
            }
            lastAppliedDeltaSeqRef.current = deltaSeq;
          }
          if (
            round !== null &&
            !savedReasoningRoundsRef.current.has(round) &&
            text
          ) {
            reasoningEpoch = resolvedEpoch;
            pendingReasoning.set(round, (pendingReasoning.get(round) ?? "") + text);
            reasoningTimer ??= setTimeout(
              flushReasoning,
              REASONING_FLUSH_INTERVAL_MS,
            );
          }
          if (!inBootstrapRef.current && message.id) {
            connection?.confirmEventId(message.id);
          }
        }
        return;
      }

      const outcome = dispatchWireEvent(message.event, data, dispatch, {
        enqueueTextDelta,
        flushPendingText,
        runId,
        currentEpoch: executionEpochRef.current.epoch,
        onSnapshotEpoch: (snapshotEpoch, snapshot) => {
          const currentEpoch = executionEpochRef.current.epoch;
          if (currentEpoch !== null && snapshotEpoch < currentEpoch) return false;
          const epochChanged = snapshotEpoch > (currentEpoch ?? -1);
          const isTerminal = isTerminalRunStatus(snapshot.status);
          const isReset = epochChanged || snapshot.snapshot_mode !== "reconcile";
          savedReasoningRoundsRef.current = new Set(
            snapshot.saved_reasoning_rounds ?? [],
          );
          if (isReset) {
            inBootstrapRef.current =
              !isTerminal &&
              snapshot.status !== "waiting_for_user_action" &&
              snapshot.cache_complete !== false;
            lastAppliedDeltaSeqRef.current = 0;
            confirmCursor(null);
            if (epochChanged || !isTerminal) {
              discardPendingText();
            }
            clearTimeout(reasoningTimer);
            reasoningTimer = undefined;
            pendingReasoning.clear();
            reasoningEpoch = snapshotEpoch;
            executionEpochRef.current.epoch = snapshotEpoch;
            clearLiveReasoning(sessionId, runId);
          } else if (savedReasoningRoundsRef.current.size > 0) {
            for (const round of savedReasoningRoundsRef.current) {
              pendingReasoning.delete(round);
            }
            filterSavedLiveReasoning(
              sessionId,
              runId,
              savedReasoningRoundsRef.current,
            );
          }
          return true;
        },
        onHeartbeat: (at) => {
          lastHeartbeatAtRef.current = at;
        },
        onSnapshot: snapshotRef.current,
      }, message.id);
      if (!outcome) {
        return;
      }
      if (outcome.kind === "snapshot_live" || outcome.kind === "snapshot_waiting"
          || outcome.kind === "snapshot_terminal"
          || (outcome.kind === "run_event" && outcome.eventRunId === runId
            && outcome.eventType === "run_reasoning_round_saved")) {
        reasoningChangedRef.current?.(runId);
      }
      if (outcome.kind === "snapshot_live") {
        snapshotReceived = true;
      }
      if (outcome.kind === "run_event") {
        if (!inBootstrapRef.current && message.id) {
          confirmCursor(message.id);
        }
        if (
          outcome.eventRunId === runId &&
          (outcome.eventType === "completed" ||
            outcome.eventType === "failed" ||
            outcome.eventType === "cancelled")
        ) {
          terminalEventSeen = true;
          clearPendingReasoning();
          clearLiveReasoning(sessionId, runId);
        }
        reconcileRef.current?.({
          eventType: outcome.eventType,
          subRunId: outcome.subRunId,
        });
      }
      if (
        outcome.kind === "snapshot_terminal" ||
        outcome.kind === "snapshot_waiting"
      ) {
        if (outcome.kind === "snapshot_terminal") {
          clearLiveReasoning(sessionId, runId);
        }
        // 服务端在终态/等待态会主动结束流；本地立刻关流阻止退避重连，并触发强制消息对账。
        closeConnection();
        dispatch({ type: "closed" });
        reconcileRef.current?.({ forceMessages: true });
        return;
      }
      if (outcome.kind === "interrupted") {
        if (!snapshotReceived) {
          // 新连接尚未收到首个权威快照时，服务端会继续发送 snapshot；
          // 此处不再次换线，避免持续中断信号导致重连风暴。
          return;
        }
        // 服务端在同代次内不会重复快照；收到中断后关闭旧流并触发全新连接（无 Last-Event-ID）拉取权威 snapshot。
        closeConnection();
        setReconnectGeneration((generation) => generation + 1);
      }
    };

    try {
      connection = streamConnector(effectiveStreamUrl, {
        fetch: customFetch,
        manualLastEventId: true,
        onError: (errorInfo) => {
          if (!acceptEvents) {
            return;
          }
          // 已收到当前 Run 终态 run_event 预告后若服务端直接 EOF 结束流（无终态 snapshot），
          // 立即安静关流阻止 sse.ts 误判断线重连，并交由控制器接管单次有界兜底。
          if (terminalEventSeen && errorInfo.reason === "stream_closed") {
            flushPendingText();
            closeConnection();
            dispatch({ type: "closed" });
            return;
          }
          // 断线或 401/403/404 停流前先刷出缓冲草稿，保证用户看到的保留文本不缺失最后 1 帧。
          flushPendingText();
          dispatch({ type: "error" });
          if (errorInfo.fatal || terminalEventSeen) {
            // 401/403/404 等不可恢复错误或终态事件后的断流永久停流，本地同步断开句柄。
            closeConnection();
          }
        },
        onEvent: handleEvent,
        onOpen: () => {
          if (!acceptEvents) {
            return;
          }
          dispatch({ type: "open" });
        },
      });
    } catch {
      dispatch({ type: "error" });
      return;
    }
    if (!acceptEvents) {
      connection.close();
      return;
    }
    connectionRef.current = connection;

    return () => {
      // 仅当同一 Run 仍处于挂载态收尾关流（例如查询先确认终态）时同步 flush 缓冲；
      // 切 Run 或组件卸载时直接丢弃缓冲并取消挂起帧，避免跨 Run 串染或卸载后派发。
      if (mountedRef.current && latestRunIdRef.current === runId) {
        flushPendingText();
      } else {
        discardPendingText();
      }
      closeConnection();
    };
  }, [
    cancelScheduledTextFlush,
    customFetch,
    discardPendingText,
    enqueueTextDelta,
    flushPendingText,
    mode,
    runId,
    shouldConnect,
    reconnectGeneration,
    sessionId,
    streamConnector,
    streamUrl,
  ]);

  return {
    closeTerminal,
    connection: connectionRef.current,
    lastHeartbeatAtRef,
    get reasoning() {
      return getLiveReasoningRounds(sessionId, runId);
    },
    settleTerminal,
    state,
    syncStatus,
  };
}
