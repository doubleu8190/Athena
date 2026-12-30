import {
  useCallback,
  useEffect,
  useMemo,
  useReducer,
  useRef,
  type Dispatch,
  type MutableRefObject,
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
  getLiveReasoningRounds,
} from "./liveReasoningStore";
import {
  isTerminalRunStatus,
  type ReasoningRound,
  type RunStatus,
} from "./model";
import {
  INITIAL_RUN_STREAM_STATE,
  runStreamMode,
  runStreamReducer,
  type RunStreamAction,
  type RunStreamState,
  type WorkflowNodeEventType,
} from "./runStream";
import { isRecord, parseEventData } from "./sseParsers";

export type RunStreamConnector = (
  url: string,
  options: ConnectEventStreamOptions,
) => EventStreamConnection;

export interface RunStreamReconcileContext {
  eventType?: string;
  forceMessages?: boolean;
}

interface UseRunStreamOptions {
  enabled?: boolean;
  /** 可选自定义 fetch，供单测或特殊环境注入。 */
  fetch?: SseFetch;
  onReconcile?: (context?: RunStreamReconcileContext) => void;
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
  settleTerminal: (runId: string, status: RunStatus) => void;
  state: RunStreamState;
  reasoning: readonly ReasoningRound[];
  syncStatus: (runId: string, status: RunStatus) => void;
}

const SUPPORTED_RUN_STREAM_EVENTS = new Set([
  "text_delta",
  "reasoning_delta",
  "run_completed",
  "run_failed",
  "run_cancelled",
  "run_waiting_for_user_action",
  "superstep_completed",
  "node_started",
  "node_completed",
  "node_interrupted",
  "node_failed",
  "tool_completed",
  "interrupt_raised",
  "interrupt_resolved",
  "interrupt_created",
  "lease_switched",
]);

const GRAPH_TERMINAL_EVENTS: Record<string, RunStatus> = {
  run_completed: "completed",
  run_failed: "failed",
  run_cancelled: "cancelled",
};

const GRAPH_RECONCILE_EVENTS = new Set([
  "superstep_completed",
  "tool_completed",
  "interrupt_raised",
  "interrupt_resolved",
  "interrupt_created",
]);

const WORKFLOW_NODE_EVENTS = new Set<WorkflowNodeEventType>([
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

interface TextFlushDependencies {
  connectionRef: MutableRefObject<EventStreamConnection | null>;
  dispatch: Dispatch<RunStreamAction>;
  executionEpochRef: MutableRefObject<{
    epoch: number | null;
    runId: string | null;
  }>;
  pendingCursorRef: MutableRefObject<string | null>;
  pendingDeltaSeqRef: MutableRefObject<number | undefined>;
  pendingTextEpochRef: MutableRefObject<number | null>;
  pendingTextRef: MutableRefObject<string>;
  textFlushHandleRef: MutableRefObject<{
    id: number;
    kind: "raf" | "timeout";
  } | null>;
}

function useTextDeltaBatcher({
  connectionRef,
  dispatch,
  executionEpochRef,
  pendingCursorRef,
  pendingDeltaSeqRef,
  pendingTextEpochRef,
  pendingTextRef,
  textFlushHandleRef,
}: TextFlushDependencies) {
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
  }, [textFlushHandleRef]);

  const discardPendingText = useCallback(() => {
    cancelScheduledTextFlush();
    pendingTextRef.current = "";
    pendingTextEpochRef.current = null;
    pendingDeltaSeqRef.current = undefined;
    pendingCursorRef.current = null;
  }, [
    cancelScheduledTextFlush,
    pendingCursorRef,
    pendingDeltaSeqRef,
    pendingTextEpochRef,
    pendingTextRef,
  ]);

  const flushPendingText = useCallback(() => {
    cancelScheduledTextFlush();
    const buffered = pendingTextRef.current;
    const epoch = pendingTextEpochRef.current;
    const deltaSeq = pendingDeltaSeqRef.current;
    const cursor = pendingCursorRef.current;
    const confirmedEpoch = executionEpochRef.current;
    if (!buffered) {
      return;
    }
    pendingTextRef.current = "";
    pendingTextEpochRef.current = null;
    pendingDeltaSeqRef.current = undefined;
    pendingCursorRef.current = null;
    if (epoch !== null && confirmedEpoch.epoch === epoch) {
      dispatch({
        deltaSequence: deltaSeq,
        epoch,
        text: buffered,
        type: "text_delta",
      });
      if (cursor) {
        connectionRef.current?.confirmEventId(cursor);
      }
    }
  }, [
    cancelScheduledTextFlush,
    connectionRef,
    dispatch,
    executionEpochRef,
    pendingCursorRef,
    pendingDeltaSeqRef,
    pendingTextEpochRef,
    pendingTextRef,
  ]);

  const enqueueTextDelta = useCallback(
    (
      text: string,
      epoch: number,
      deltaSequence?: number,
      eventId?: string,
    ) => {
      if (executionEpochRef.current.epoch !== epoch) return;
      if (
        pendingTextEpochRef.current !== null &&
        pendingTextEpochRef.current !== epoch
      ) {
        discardPendingText();
      }
      if (
        deltaSequence !== undefined &&
        deltaSequence > 0 &&
        deltaSequence <= (pendingDeltaSeqRef.current ?? 0)
      ) {
        return;
      }
      pendingTextEpochRef.current = epoch;
      pendingTextRef.current += text;
      if (deltaSequence !== undefined) {
        pendingDeltaSeqRef.current = deltaSequence;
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
        const bufferedCursor = pendingCursorRef.current;
        const confirmedEpoch = executionEpochRef.current;
        if (!buffered) {
          return;
        }
        pendingTextRef.current = "";
        pendingTextEpochRef.current = null;
        pendingDeltaSeqRef.current = undefined;
        pendingCursorRef.current = null;
        if (bufferedEpoch !== null && confirmedEpoch.epoch === bufferedEpoch) {
          dispatch({
            deltaSequence: bufferedDeltaSeq,
            epoch: bufferedEpoch,
            text: buffered,
            type: "text_delta",
          });
          if (bufferedCursor) {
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
      const id = globalThis.setTimeout(flushFrame, 16) as unknown as number;
      textFlushHandleRef.current = { id, kind: "timeout" };
    },
    [
      connectionRef,
      discardPendingText,
      dispatch,
      executionEpochRef,
      pendingCursorRef,
      pendingDeltaSeqRef,
      pendingTextEpochRef,
      pendingTextRef,
      textFlushHandleRef,
    ],
  );

  return {
    cancelScheduledTextFlush,
    discardPendingText,
    enqueueTextDelta,
    flushPendingText,
  };
}

export function useRunStream({
  enabled = true,
  fetch: customFetch,
  onReconcile,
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

  const connectionRef = useRef<EventStreamConnection | null>(null);
  const reconcileRef = useRef(onReconcile);
  const statusRef = useRef(status);
  const latestRunIdRef = useRef(runId);
  latestRunIdRef.current = runId;
  const activeRunIdRef = useRef<string | null>(null);
  const executionEpochRef = useRef<{ epoch: number | null; runId: string | null }>({
    epoch: null,
    runId: null,
  });
  const mountedRef = useRef(true);
  const pendingTextRef = useRef("");
  const pendingTextEpochRef = useRef<number | null>(null);
  const pendingDeltaSeqRef = useRef<number | undefined>(undefined);
  const pendingCursorRef = useRef<string | null>(null);
  const lastAppliedDeltaSeqRef = useRef(0);
  const lastConfirmedEventIdRef = useRef<{ runId: string | null; id: string | null }>({
    id: null,
    runId: null,
  });
  const handledWaitingEpochRef = useRef<{ runId: string | null; epoch: number | null }>({
    epoch: null,
    runId: null,
  });
  const reasoningSuperstepToRoundRef = useRef<{
    runId: string | null;
    map: Map<number, number>;
  }>({
    map: new Map(),
    runId: null,
  });
  const textFlushHandleRef = useRef<{
    id: number;
    kind: "raf" | "timeout";
  } | null>(null);
  const {
    cancelScheduledTextFlush,
    discardPendingText,
    enqueueTextDelta,
    flushPendingText,
  } = useTextDeltaBatcher({
    connectionRef,
    dispatch,
    executionEpochRef,
    pendingCursorRef,
    pendingDeltaSeqRef,
    pendingTextEpochRef,
    pendingTextRef,
    textFlushHandleRef,
  });
  const mode = runStreamMode(status);
  const alreadyTerminalInStream =
    Boolean(runId) &&
    state.runId === runId &&
    isTerminalRunStatus(state.status) &&
    (state.connection === "closed" || state.connection === "error");
  const shouldConnect = Boolean(
    enabled && runId && mode === "live" && !alreadyTerminalInStream,
  );
  const streamUrl = useMemo(
    () => (runId ? runStreamUrl(sessionId, runId) : ""),
    [runId, sessionId],
  );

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
    statusRef.current = status;
  }, [status]);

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
    closeTerminal(runId, status);
  }, [closeTerminal, runId, status]);

  useEffect(() => {
    if (!shouldConnect || !runId) {
      return;
    }

    if (activeRunIdRef.current !== runId) {
      discardPendingText();
    }
    if (executionEpochRef.current.runId !== runId) {
      executionEpochRef.current = { runId, epoch: null };
      lastConfirmedEventIdRef.current = { runId, id: null };
      handledWaitingEpochRef.current = { runId, epoch: null };
      lastAppliedDeltaSeqRef.current = 0;
      reasoningSuperstepToRoundRef.current = { runId, map: new Map() };
      clearLiveReasoning(sessionId, runId);
    }
    activeRunIdRef.current = runId;
    dispatch({ runId, status: statusRef.current, type: "start" });

    let acceptEvents = true;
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
    const resolveEpoch = (rawEpoch: unknown, fallback = 1): number => {
      const currentEpoch = executionEpochRef.current.epoch;
      if (typeof rawEpoch === "number" && Number.isSafeInteger(rawEpoch) && rawEpoch >= 0) {
        return rawEpoch;
      }
      return currentEpoch ?? fallback;
    };
    const handleSettled = (
      nextStatus: RunStatus,
      epoch: number,
    ) => {
      flushPendingText();
      clearPendingReasoning();
      clearLiveReasoning(sessionId, runId);
      dispatch({ epoch, status: nextStatus, type: "graph_settled" });
      closeConnection();
      dispatch({ type: "closed" });
      reconcileRef.current?.({ forceMessages: true });
      reasoningChangedRef.current?.(runId);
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
      const isGraphEnvelope =
        typeof data.mode === "string" || typeof data.execution_epoch === "number";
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
          lastAppliedDeltaSeqRef.current = 0;
          executionEpochRef.current = { runId, epoch };
          reasoningEpoch = epoch;
          dispatch({ epoch, type: "stream_resumed" });
        } else if (epoch > currentEpoch) {
          discardPendingText();
          clearPendingReasoning();
          clearLiveReasoning(sessionId, runId);
          lastAppliedDeltaSeqRef.current = 0;
          executionEpochRef.current = { runId, epoch };
          reasoningEpoch = epoch;
          dispatch({ epoch, type: "stream_resumed" });
        }
      }
      if (message.event === "lease_switched") {
        return;
      }
      if (message.event in GRAPH_TERMINAL_EVENTS && data.run_id === runId) {
        const terminalStatus = GRAPH_TERMINAL_EVENTS[message.event];
        confirmCursor(message.id);
        handleSettled(terminalStatus, resolveEpoch(epoch));
        return;
      }
      if (
        message.event === "run_waiting_for_user_action" &&
        data.run_id === runId
      ) {
        const waitingEpoch = resolveEpoch(epoch);
        const handledWaiting = handledWaitingEpochRef.current;
        if (
          handledWaiting.runId === runId &&
          handledWaiting.epoch !== null &&
          waitingEpoch <= handledWaiting.epoch
        ) {
          confirmCursor(message.id);
          return;
        }
        handledWaitingEpochRef.current = { runId, epoch: waitingEpoch };
        confirmCursor(message.id);
        handleSettled("waiting_for_user_action", waitingEpoch);
        return;
      }
      if (
        WORKFLOW_NODE_EVENTS.has(message.event as WorkflowNodeEventType) &&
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
          eventType: message.event as WorkflowNodeEventType,
          nodeId: data.node_id.trim(),
          type: "workflow_node_event",
        });
        confirmCursor(message.id);
        return;
      }
      if (GRAPH_RECONCILE_EVENTS.has(message.event) && data.run_id === runId) {
        confirmCursor(message.id);
        if (message.event === "superstep_completed") {
          reasoningChangedRef.current?.(runId);
        }
        reconcileRef.current?.({
          eventType: message.event,
          forceMessages: message.event === "superstep_completed",
        });
        return;
      }
      if (message.event === "text_delta") {
        const resolvedEpoch = resolveEpoch(epoch);
        const rawText =
          isRecord(data.payload) && typeof data.payload.text === "string"
            ? data.payload.text
            : typeof data.text === "string"
              ? data.text
              : "";
        if (
          data.run_id === runId &&
          resolvedEpoch === executionEpochRef.current.epoch &&
          rawText
        ) {
          const payloadSeq =
            isRecord(data.payload) &&
            typeof data.payload.delta_sequence === "number" &&
            Number.isSafeInteger(data.payload.delta_sequence) &&
            data.payload.delta_sequence > 0
              ? data.payload.delta_sequence
              : undefined;
          const envelopeSeq =
            typeof data.seq === "number" &&
            Number.isSafeInteger(data.seq) &&
            data.seq > 0
              ? data.seq
              : undefined;
          const deltaSeq = payloadSeq ?? envelopeSeq;
          if (
            deltaSeq !== undefined &&
            deltaSeq <= lastAppliedDeltaSeqRef.current
          ) {
            return;
          }
          if (deltaSeq !== undefined) {
            lastAppliedDeltaSeqRef.current = deltaSeq;
          }
          enqueueTextDelta(rawText, resolvedEpoch, deltaSeq, message.id);
        }
        return;
      }
      if (message.event === "reasoning_delta") {
        const resolvedEpoch = resolveEpoch(epoch, 1);
        if (
          data.run_id === runId &&
          resolvedEpoch === executionEpochRef.current.epoch
        ) {
          const payloadObj = isRecord(data.payload) ? data.payload : {};
          const rawRound = payloadObj.round_no;
          let round = 1;
          if (
            typeof rawRound === "number" &&
            Number.isSafeInteger(rawRound) &&
            rawRound > 0
          ) {
            round = rawRound;
          } else if (
            typeof data.superstep === "number" &&
            Number.isSafeInteger(data.superstep) &&
            data.superstep >= 0
          ) {
            if (reasoningSuperstepToRoundRef.current.runId !== runId) {
              reasoningSuperstepToRoundRef.current = { runId, map: new Map() };
            }
            const roundMap = reasoningSuperstepToRoundRef.current.map;
            const existingRound = roundMap.get(data.superstep);
            if (existingRound !== undefined) {
              round = existingRound;
            } else {
              round = roundMap.size + 1;
              roundMap.set(data.superstep, round);
            }
          }
          const text =
            typeof payloadObj.text === "string"
              ? payloadObj.text
              : typeof data.text === "string"
                ? data.text
                : "";
          if (text) {
            reasoningEpoch = resolvedEpoch;
            pendingReasoning.set(round, (pendingReasoning.get(round) ?? "") + text);
            reasoningTimer ??= setTimeout(
              flushReasoning,
              REASONING_FLUSH_INTERVAL_MS,
            );
          }
          confirmCursor(message.id);
        }
        return;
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
          flushPendingText();
          dispatch({ type: "error" });
          if (errorInfo.fatal) {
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
    sessionId,
    streamConnector,
    streamUrl,
  ]);

  return {
    closeTerminal,
    connection: connectionRef.current,
    get reasoning() {
      return getLiveReasoningRounds(sessionId, runId);
    },
    settleTerminal,
    state,
    syncStatus,
  };
}
