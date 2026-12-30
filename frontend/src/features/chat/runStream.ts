import { listMessages } from "./api";
import {
  isTerminalRunStatus,
  type ConversationMessage,
  type ConversationMessagePage,
  type RunStatus,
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
  "ingest_input",
  "compact_context",
  "llm_node",
  "tool_exec",
  "human_input",
  "dispatch_subagent",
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
  connection: RunStreamConnection;
  executionEpoch: number | null;
  lastAppliedDeltaSeq: number;
  notice: string | null;
  runId: string | null;
  status: RunStatus | null;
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
  | { type: "stream_resumed"; epoch: number; status?: RunStatus }
  | {
      type: "text_delta";
      text: string;
      epoch: number;
      deltaSequence?: number;
    }
  | {
      type: "workflow_node_event";
      durationMs?: number;
      errorCode?: string;
      eventType: WorkflowNodeEventType;
      nodeId: string;
    }
  | { type: "graph_settled"; epoch: number; status: RunStatus };

export const INITIAL_RUN_STREAM_STATE: RunStreamState = {
  connection: "idle",
  executionEpoch: null,
  lastAppliedDeltaSeq: 0,
  notice: null,
  runId: null,
  status: null,
  transientText: "",
  workflowNodeSteps: [],
};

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
      return { ...state, connection: "open" };
    case "error":
      return {
        ...state,
        connection: "error",
        notice: "实时连接中断，已保留当前文本，正在尝试重新同步。",
      };
    case "closed":
      return { ...state, connection: "closed" };
    case "stream_resumed": {
      const epochAdvanced =
        state.executionEpoch !== null && action.epoch > state.executionEpoch;
      return {
        ...state,
        connection: "open",
        executionEpoch: action.epoch,
        lastAppliedDeltaSeq: epochAdvanced ? 0 : state.lastAppliedDeltaSeq,
        notice: null,
        status: action.status ?? state.status,
        transientText: epochAdvanced ? "" : state.transientText,
      };
    }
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
      return { ...state, workflowNodeSteps: nextSteps };
    }
    case "graph_settled": {
      if (
        state.executionEpoch !== null &&
        action.epoch < state.executionEpoch
      ) {
        return state;
      }
      const epochChanged = state.executionEpoch !== action.epoch;
      const terminal = isTerminalRunStatus(action.status);
      return {
        ...state,
        connection: "closed",
        executionEpoch: action.epoch,
        notice: null,
        status: action.status,
        transientText:
          !terminal || epochChanged ? "" : state.transientText,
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

export interface TerminalTargetMatcher {
  runId: string;
  status: "completed";
}

/** 校验消息集合中是否已存在当前终态 Run 的权威目标消息。 */
export function hasTerminalTargetMessage(
  messages: readonly ConversationMessage[],
  matcher: TerminalTargetMatcher,
): boolean {
  return messages.some(
    (message) =>
      message.role === "assistant" &&
      message.run_id === matcher.runId &&
      message.status === "completed",
  );
}

export interface BoundedTerminalFallbackResult {
  page: ConversationMessagePage;
  targetFound: boolean;
}

/**
 * 终态单次有界兜底刷新：
 * 仅在极少数快照裁剪或断流场景下调用，固定发起 1 次 GET /sessions/{id}/messages?limit=20。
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
