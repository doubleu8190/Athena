import { listMessages } from "./api";
import {
  isTerminalRunStatus,
  type ConversationMessage,
  type ConversationMessagePage,
  type PendingSubagentApproval,
  type PendingSubagentInput,
  type RunEvent,
  type RunSnapshotPayload,
  type RunStatus,
  type RunStreamMessage,
  type SubagentTaskSummary,
} from "./model";

export type RunStreamConnection =
  | "idle"
  | "connecting"
  | "open"
  | "interrupted"
  | "error"
  | "closed";

export type WorkflowNodeStepStatus =
  | "running"
  | "completed"
  | "interrupted"
  | "failed";

export interface WorkflowNodeStep {
  durationMs?: number;
  errorCode?: string;
  nodeId: string;
  status: WorkflowNodeStepStatus;
}

export type WorkflowNodeEventType =
  | "node_started"
  | "node_completed"
  | "node_interrupted"
  | "node_failed";

const BUILTIN_CONVERSATION_NODE_IDS = new Set([
  "llm",
  "tool",
  "tools",
  "context_compact",
  "subagent",
]);

function workflowNodeStatusForEvent(
  eventType: WorkflowNodeEventType,
): WorkflowNodeStepStatus {
  switch (eventType) {
    case "node_started":
      return "running";
    case "node_completed":
      return "completed";
    case "node_interrupted":
      return "interrupted";
    case "node_failed":
      return "failed";
  }
}

export interface RunStreamState {
  assistantMessageId: string | null;
  bootstrapping: boolean;
  cacheComplete: boolean;
  connection: RunStreamConnection;
  events: RunEvent[];
  executionEpoch: number | null;
  finalOutputText: string | null;
  hasSnapshot: boolean;
  incompleteReason: string | null;
  lastAppliedDeltaSeq: number;
  lastHeartbeatAt: string | null;
  messages: RunStreamMessage[];
  messagesComplete: boolean;
  notice: string | null;
  pendingSubagentApprovals: PendingSubagentApproval[];
  pendingSubagentInputs: PendingSubagentInput[];
  reportMessageId: string | null;
  runId: string | null;
  savedReasoningRounds: number[];
  status: RunStatus | null;
  subagentTasks: SubagentTaskSummary[];
  /** 是否已收到终态权威 snapshot；仅收到终态 run_event 预告时保持 false，避免提前切断 SSE 丢弃紧随其后的自包含快照。 */
  terminalSnapshotReceived: boolean;
  transientText: string;
  workflowNodeSteps: WorkflowNodeStep[];
}

export type RunStreamAction =
  | { type: "start"; runId: string; status: RunStatus | null }
  | { type: "sync_status"; runId: string; status: RunStatus }
  | { type: "query_terminal"; runId: string; status: RunStatus }
  | { type: "settle_terminal"; runId: string; status: RunStatus }
  | { type: "open" }
  | { type: "error" }
  | { type: "closed" }
  | { type: "heartbeat"; at: string }
  | { type: "stream_interrupted"; reason: string }
  | {
      type: "stream_resumed";
      epoch: number;
      cacheComplete: boolean;
      status?: RunStatus;
    }
  | {
      type: "bootstrap_complete";
      cacheComplete: boolean;
      incompleteReason?: string | null;
    }
  | {
      type: "text_delta";
      text: string;
      epoch: number;
      deltaSequence?: number;
      roundNo?: number;
    }
  | { type: "run_event"; event: RunEvent }
  | {
      type: "workflow_node_event";
      durationMs?: number;
      errorCode?: string;
      eventType: WorkflowNodeEventType;
      nodeId: string;
    }
  | { type: "snapshot"; epoch: number; payload: RunSnapshotPayload };

export const MAX_RUN_STREAM_EVENTS = 256;

export const INITIAL_RUN_STREAM_STATE: RunStreamState = {
  assistantMessageId: null,
  bootstrapping: false,
  cacheComplete: true,
  connection: "idle",
  events: [],
  executionEpoch: null,
  finalOutputText: null,
  hasSnapshot: false,
  incompleteReason: null,
  lastAppliedDeltaSeq: 0,
  lastHeartbeatAt: null,
  messages: [],
  messagesComplete: false,
  notice: null,
  pendingSubagentApprovals: [],
  pendingSubagentInputs: [],
  reportMessageId: null,
  runId: null,
  savedReasoningRounds: [],
  status: null,
  subagentTasks: [],
  terminalSnapshotReceived: false,
  transientText: "",
  workflowNodeSteps: [],
};

function boundRunEvents(events: RunEvent[]): RunEvent[] {
  return events.length > MAX_RUN_STREAM_EVENTS
    ? events.slice(events.length - MAX_RUN_STREAM_EVENTS)
    : events;
}

function eventStatus(type: string): RunStatus | null {
  switch (type) {
    case "queued":
    case "run_queued":
    case "approval_resumed":
    case "resumed":
      return "queued";
    case "started":
    case "run_started":
      return "running";
    case "waiting_for_user_action":
    case "run_waiting_for_user_action":
      return "waiting_for_user_action";
    case "waiting_for_subagents":
      return "waiting_for_subagents";
    case "cancel_requested":
    case "run_cancelling":
      return "cancelling";
    case "completed":
    case "run_completed":
      return "completed";
    case "failed":
    case "run_failed":
      return "failed";
    case "cancelled":
    case "run_cancelled":
      return "cancelled";
    default:
      return null;
  }
}

export function completedEventAssistantMessageId(
  events: readonly RunEvent[],
  runId: string,
): string | null {
  for (let index = events.length - 1; index >= 0; index -= 1) {
    const event = events[index];
    if (
      event.run_id === runId &&
      event.type === "completed" &&
      typeof event.payload.assistant_message_id === "string" &&
      event.payload.assistant_message_id
    ) {
      return event.payload.assistant_message_id;
    }
  }
  return null;
}

export function failedEventReportMessageId(
  events: readonly RunEvent[],
  runId: string,
): string | null {
  for (let index = events.length - 1; index >= 0; index -= 1) {
    const event = events[index];
    if (
      event.run_id === runId &&
      event.type === "failed" &&
      typeof event.payload.response_message_id === "string" &&
      event.payload.response_message_id
    ) {
      return event.payload.response_message_id;
    }
  }
  return null;
}

function interruptedNotice(reason: string): string {
  if (reason === "redis_unavailable") {
    return "实时连接暂时不可用，已保留当前文本，正在等待权威快照重新同步。";
  }
  if (reason === "stream_gap") {
    return "实时事件存在缺口，已保留当前文本，正在重新同步。";
  }
  return "实时事件流已中断，已保留当前文本，正在等待权威快照重新同步。";
}

export function runStreamReducer(
  state: RunStreamState,
  action: RunStreamAction,
): RunStreamState {
  switch (action.type) {
    case "start":
      if (state.runId !== action.runId) {
        return {
          ...INITIAL_RUN_STREAM_STATE,
          connection: "connecting",
          runId: action.runId,
          status: action.status,
        };
      }
      return {
        ...state,
        connection: "connecting",
        status: action.status ?? state.status,
      };
    case "sync_status":
      if (state.runId !== action.runId) {
        return {
          ...INITIAL_RUN_STREAM_STATE,
          runId: action.runId,
          status: action.status,
        };
      }
      return { ...state, status: action.status };
    case "query_terminal":
      if (state.runId !== action.runId) {
        return state;
      }
      return { ...state, connection: "closed", status: action.status };
    case "settle_terminal":
      if (state.runId !== action.runId) {
        return state;
      }
      return {
        ...state,
        connection: "closed",
        notice: null,
        status: action.status,
        transientText: "",
      };
    case "open":
      return {
        ...state,
        connection: "open",
      };
    case "error":
      return {
        ...state,
        connection: "error",
        notice: "实时连接中断，已保留当前文本，正在尝试重新同步。",
      };
    case "closed":
      return { ...state, connection: "closed" };
    case "heartbeat":
      return { ...state, lastHeartbeatAt: action.at };
    case "stream_interrupted":
      return {
        ...state,
        connection: "interrupted",
        notice: interruptedNotice(action.reason),
      };
    case "stream_resumed":
      return {
        ...state,
        bootstrapping: false,
        cacheComplete: action.cacheComplete,
        connection: "open",
        executionEpoch: action.epoch,
        incompleteReason: action.cacheComplete ? null : state.incompleteReason,
        notice: null,
        status: action.status ?? state.status,
      };
    case "bootstrap_complete":
      return {
        ...state,
        bootstrapping: false,
        cacheComplete: action.cacheComplete,
        incompleteReason: action.incompleteReason ?? null,
        notice: action.cacheComplete
          ? null
          : "实时内容暂不完整，等待保存后同步。",
      };
    case "text_delta":
      if (!action.text || state.executionEpoch !== action.epoch) {
        return state;
      }
      if (
        action.deltaSequence !== undefined &&
        action.deltaSequence > 0 &&
        action.deltaSequence <= state.lastAppliedDeltaSeq
      ) {
        return state;
      }
      return {
        ...state,
        connection: state.connection === "closed" ? state.connection : "open",
        lastAppliedDeltaSeq:
          action.deltaSequence !== undefined && action.deltaSequence > 0
            ? action.deltaSequence
            : state.lastAppliedDeltaSeq,
        transientText: state.transientText + action.text,
      };
    case "run_event": {
      if (
        state.events.length >= MAX_RUN_STREAM_EVENTS &&
        action.event.sequence < state.events[0].sequence
      ) {
        return state;
      }
      if (
        state.events.some(
          (event) =>
            event.id === action.event.id ||
            event.sequence === action.event.sequence,
        )
      ) {
        return state;
      }
      const needsSort =
        state.events.length > 0 &&
        action.event.sequence < state.events[state.events.length - 1].sequence;
      const nextEvents = [...state.events, action.event];
      if (needsSort) {
        nextEvents.sort((a, b) => a.sequence - b.sequence);
      }
      const boundedEvents = boundRunEvents(nextEvents);
      return {
        ...state,
        assistantMessageId:
          action.event.run_id === state.runId &&
          action.event.type === "completed"
            ? completedEventAssistantMessageId(boundedEvents, action.event.run_id) ??
              state.assistantMessageId
            : state.assistantMessageId,
        events: boundedEvents,
        reportMessageId:
          action.event.run_id === state.runId &&
          action.event.type === "failed"
            ? failedEventReportMessageId(boundedEvents, action.event.run_id) ??
              state.reportMessageId
            : state.reportMessageId,
        status: eventStatus(action.event.type) ?? state.status,
      };
    }
    case "workflow_node_event": {
      const nodeId = action.nodeId.trim();
      if (!nodeId || BUILTIN_CONVERSATION_NODE_IDS.has(nodeId)) {
        return state;
      }
      const nextStep: WorkflowNodeStep = {
        durationMs: action.durationMs,
        errorCode: action.errorCode,
        nodeId,
        status: workflowNodeStatusForEvent(action.eventType),
      };
      const existingIndex = state.workflowNodeSteps.findIndex(
        (step) => step.nodeId === nodeId,
      );
      const nextSteps =
        existingIndex === -1
          ? [...state.workflowNodeSteps, nextStep]
          : state.workflowNodeSteps.map((step, index) =>
              index === existingIndex ? nextStep : step,
            );
      return {
        ...state,
        workflowNodeSteps: nextSteps,
      };
    }
    case "snapshot": {
      const authoritativeStatus = action.payload.status;
      if (
        state.executionEpoch !== null &&
        action.epoch < state.executionEpoch
      ) {
        return state;
      }
      const epochChanged = state.executionEpoch !== action.epoch;
      const terminalSnapshot = isTerminalRunStatus(authoritativeStatus);
      const isReconcile =
        action.payload.snapshot_mode === "reconcile" &&
        !epochChanged &&
        !terminalSnapshot;
      const cacheComplete = action.payload.cache_complete !== false;
      const incompleteReason = action.payload.incomplete_reason ?? null;
      const savedReasoningRounds =
        action.payload.saved_reasoning_rounds ?? state.savedReasoningRounds;
      const snapshotAssistantMessageId =
        action.payload.assistant_message_id ??
        (state.runId
          ? completedEventAssistantMessageId(action.payload.events, state.runId)
          : null);
      const snapshotReportMessageId =
        action.payload.response_message_id ??
        (state.runId
          ? failedEventReportMessageId(action.payload.events, state.runId)
          : null);
      return {
        ...state,
        assistantMessageId: isReconcile
          ? (snapshotAssistantMessageId ?? state.assistantMessageId)
          : snapshotAssistantMessageId,
        bootstrapping: isReconcile
          ? state.bootstrapping
          : !terminalSnapshot && cacheComplete,
        cacheComplete,
        connection:
          authoritativeStatus === "waiting_for_user_action" ||
          terminalSnapshot
            ? "closed"
            : "open",
        events:
          isReconcile && action.payload.events.length === 0
            ? state.events
            : boundRunEvents(action.payload.events),
        executionEpoch: action.epoch,
        finalOutputText: isReconcile
          ? (action.payload.final_output_text ?? state.finalOutputText)
          : (action.payload.final_output_text ?? null),
        hasSnapshot: true,
        incompleteReason,
        lastAppliedDeltaSeq: isReconcile ? state.lastAppliedDeltaSeq : 0,
        messages:
          isReconcile && action.payload.messages.length === 0
            ? state.messages
            : action.payload.messages,
        messagesComplete:
          isReconcile && action.payload.messages.length === 0
            ? state.messagesComplete
            : action.payload.messages_complete,
        // 对账快照不清空尚未落盘的临时正文；重置/切代次快照重置临时文本；终态快照交由控制器对账后显式 settle。
        transientText: isReconcile
          ? state.transientText
          : epochChanged || !terminalSnapshot
            ? ""
            : state.transientText,
        notice:
          !cacheComplete && !terminalSnapshot
            ? "实时内容暂不完整，等待保存后同步。"
            : null,
        pendingSubagentApprovals:
          action.payload.pending_subagent_approvals ?? [],
        pendingSubagentInputs: action.payload.pending_subagent_inputs ?? [],
        reportMessageId: isReconcile
          ? (snapshotReportMessageId ?? state.reportMessageId)
          : snapshotReportMessageId,
        savedReasoningRounds,
        status: authoritativeStatus,
        subagentTasks: action.payload.subagent_tasks ?? [],
        terminalSnapshotReceived: terminalSnapshot,
      };
    }
    default:
      return state;
  }
}

export type RunStreamMode = "live" | "waiting" | null;

export function runStreamMode(
  status: RunStatus | null | undefined,
): RunStreamMode {
  if (
    status === "queued" ||
    status === "running" ||
    status === "waiting_for_subagents" ||
    status === "cancelling"
  ) {
    return "live";
  }
  if (status === "waiting_for_user_action") {
    return "waiting";
  }
  return null;
}

interface ProjectRunStatusInput {
  queryStatus: RunStatus | null;
  runId: string | null;
  streamRunId: string | null;
  streamStatus: RunStatus | null;
}

export function projectRunStatus({
  queryStatus,
  runId,
  streamRunId,
  streamStatus,
}: ProjectRunStatusInput): RunStatus | null {
  // 终态不可逆，查询已确认后必须覆盖可能漏掉完成事件的 SSE 残留状态。
  if (queryStatus && isTerminalRunStatus(queryStatus)) {
    return queryStatus;
  }
  // 非终态仍优先采用 SSE，让 started、取消请求等状态先于查询显示。
  if (runId && streamRunId === runId && streamStatus) {
    return streamStatus;
  }
  return queryStatus;
}

/**
 * 将后端自包含 SSE 快照消息转换为与 /messages 接口同构的 ConversationMessage。
 */
export function toConversationMessageFromSnapshot(
  message: RunStreamMessage,
  fallbackRunId: string,
): ConversationMessage {
  return {
    completed_at: message.completed_at,
    created_at: message.created_at,
    id: message.id,
    parts: message.parts,
    has_reasoning: message.has_reasoning,
    reply_to_message_id: message.reply_to_message_id,
    role: message.role,
    run_id: message.run_id ?? fallbackRunId,
    sequence: message.sequence,
    session_id: message.session_id,
    status: message.status,
  };
}

export interface TerminalSnapshotResolution {
  /** 快照中可直接并入消息缓存的全部消息。 */
  messages: ConversationMessage[];
  /** 命中的权威终态消息（completed 最终回答或 failed 安全停止报告）。 */
  targetMessage: ConversationMessage;
}

/**
 * 校验终态 SSE 快照是否自包含完整目标消息，命中后可直接落入 TanStack Query
 * 缓存并清理 transientText，实现零额外 /events 与 /messages HTTP 往返；
 * 若因 >512KB 快照裁剪导致目标消息未包含，返回 null 交由 fetchTerminalMessagesFallback 单次兜底。
 */
export function resolveSelfContainedTerminalSnapshot(
  snapshot: RunSnapshotPayload,
  runId: string,
  triggerMessageId: string | null = null,
): TerminalSnapshotResolution | null {
  if (
    (snapshot.status !== "completed" && snapshot.status !== "failed") ||
    snapshot.has_unparseable_messages
  ) {
    // 终态快照内若存在无法解析的消息（如未知 part 类型），禁止内联收敛，
    // 交由单次有界 fetchTerminalMessagesFallback 拉取完整权威消息，避免漏消息或误匹配早先澄清助手消息。
    return null;
  }

  const convertedMessages: ConversationMessage[] = [];
  const convertedById = new Map<string, ConversationMessage>();
  for (const raw of snapshot.messages) {
    const converted = toConversationMessageFromSnapshot(raw, runId);
    convertedMessages.push(converted);
    convertedById.set(converted.id, converted);
  }
  if (convertedMessages.length === 0) {
    return null;
  }

  if (snapshot.status === "completed") {
    const expectedId =
      snapshot.assistant_message_id ??
      completedEventAssistantMessageId(snapshot.events, runId);
    if (expectedId) {
      const matched = convertedById.get(expectedId);
      if (
        matched &&
        matched.role === "assistant" &&
        matched.run_id === runId &&
        matched.status === "completed"
      ) {
        return { messages: convertedMessages, targetMessage: matched };
      }
      // 已明确给出目标 ID 但快照未包含（如超 512KB 被裁剪），不得误用旧交付消息。
      return null;
    }

    // 未显式携带 assistant_message_id 时，仅接受显式归属本 Run 的最终已完成助手消息。
    for (let index = snapshot.messages.length - 1; index >= 0; index -= 1) {
      const raw = snapshot.messages[index];
      if (
        raw.role === "assistant" &&
        raw.run_id === runId &&
        raw.status === "completed"
      ) {
        const matched = convertedById.get(raw.id);
        if (matched) {
          return { messages: convertedMessages, targetMessage: matched };
        }
      }
    }
    return null;
  }

  // failed 终态仅当显式携带安全停止报告 ID 且快照内含完整报告消息时才直接收敛。
  const reportMessageId =
    snapshot.response_message_id ??
    failedEventReportMessageId(snapshot.events, runId);
  if (!reportMessageId) {
    return null;
  }
  const reportMessage = convertedById.get(reportMessageId);
  if (
    !reportMessage ||
    reportMessage.role !== "assistant" ||
    reportMessage.run_id !== runId ||
    reportMessage.status !== "completed"
  ) {
    return null;
  }
  if (
    triggerMessageId &&
    reportMessage.reply_to_message_id !== null &&
    reportMessage.reply_to_message_id !== triggerMessageId
  ) {
    return null;
  }
  return { messages: convertedMessages, targetMessage: reportMessage };
}

export interface TerminalTargetMatcher {
  assistantMessageId?: string | null;
  reportMessageId?: string | null;
  runId: string;
  status: "completed" | "failed";
  triggerMessageId?: string | null;
}

export interface BoundedTerminalFallbackResult {
  page: ConversationMessagePage;
  targetFound: boolean;
}

/** 校验消息集合中是否已存在当前终态 Run 的权威目标消息。 */
export function hasTerminalTargetMessage(
  messages: readonly ConversationMessage[],
  matcher: TerminalTargetMatcher,
): boolean {
  if (matcher.status === "completed") {
    if (matcher.assistantMessageId) {
      return messages.some(
        (message) =>
          message.id === matcher.assistantMessageId &&
          message.role === "assistant" &&
          message.run_id === matcher.runId &&
          message.status === "completed",
      );
    }
    return messages.some(
      (message) =>
        message.role === "assistant" &&
        message.run_id === matcher.runId &&
        message.status === "completed",
    );
  }

  if (!matcher.reportMessageId) {
    return false;
  }
  const triggerMessage = matcher.triggerMessageId
    ? messages.find((message) => message.id === matcher.triggerMessageId)
    : undefined;
  return messages.some(
    (message) =>
      message.id === matcher.reportMessageId &&
      message.role === "assistant" &&
      message.run_id === matcher.runId &&
      message.status === "completed" &&
      (!matcher.triggerMessageId ||
        message.reply_to_message_id === matcher.triggerMessageId) &&
      (!triggerMessage || message.sequence > triggerMessage.sequence),
  );
}

/**
 * 终态单次有界兜底刷新：
 * 仅在极端 >512KB 快照裁剪、无终态 snapshot 断流或页面刷新无 SSE 场景下调用，
 * 固定发起 1 次 GET /sessions/{id}/messages?limit=20，绝不执行多页 while(true) 翻页或 /events 扫描。
 */
export async function fetchTerminalMessagesFallback(
  sessionId: string,
  matcher: TerminalTargetMatcher,
  branchId?: string | null,
): Promise<BoundedTerminalFallbackResult> {
  const page = await listMessages(sessionId, undefined, 20, branchId);
  return {
    page,
    targetFound: hasTerminalTargetMessage(page.items, matcher),
  };
}
