import { apiGet, apiPost, type ApiSchemas } from "../../shared/api/client";
import { submitApprovalDecision } from "../approvals/api";
import type {
  ConversationMessagePage,
  Run,
  RunListResponse,
  RunToolCallDetail,
  RunToolCallListResponse,
} from "./model";

const API_PREFIX = "/api/v1";

export function listMessages(
  sessionId: string,
  beforeSequence?: number,
  limit = 20,
  branchId?: string | null,
): Promise<ConversationMessagePage> {
  const query: {
    before_sequence?: number;
    branch_id?: string;
    limit: number;
  } = { limit };
  if (beforeSequence !== undefined) {
    query.before_sequence = beforeSequence;
  }
  if (branchId) {
    query.branch_id = branchId;
  }
  return apiGet("/api/v1/sessions/{session_id}/messages", {
    params: {
      path: { session_id: sessionId },
      query,
    },
  });
}

export function listRuns(
  sessionId: string,
  limit = 1,
  cursor?: string,
  branchId?: string | null,
): Promise<RunListResponse> {
  const query: { branch_id?: string; cursor?: string; limit: number } = {
    cursor,
    limit,
  };
  if (branchId) {
    query.branch_id = branchId;
  }
  return apiGet("/api/v1/sessions/{session_id}/runs", {
    params: {
      path: { session_id: sessionId },
      query,
    },
  });
}

export function listRunReasoning(
  sessionId: string,
  runId: string,
  afterRound: number,
) {
  return apiGet("/api/v1/sessions/{session_id}/runs/{run_id}/reasoning", {
    params: {
      path: { run_id: runId, session_id: sessionId },
      query: { after_round: afterRound },
    },
  });
}

export function getRun(sessionId: string, runId: string): Promise<Run> {
  return apiGet("/api/v1/sessions/{session_id}/runs/{run_id}", {
    params: { path: { run_id: runId, session_id: sessionId } },
  });
}

export interface SubmitRunOptions {
  /** 指定目标分支 ID；缺省时由服务端沿用活跃分支或创建默认分支。 */
  branchId?: string | null;
  /**
   * 知识库检索范围三态：
   * - null：企业默认范围（企业公共库 + 本部门共享库，项目内自动合并项目库）
   * - []：本轮显式关闭知识库检索
   * - string[]：仅检索指定的知识库 ID 列表（最多 20 个）
   */
  knowledgeBaseIds?: string[] | null;
  /** 指定对话模型配置 ID；null 表示沿用系统默认模型。 */
  modelProfileId?: string | null;
}

export function submitRun(
  sessionId: string,
  requestId: string,
  text: string,
  skillIds: string[] = [],
  inputFileIds: string[] = [],
  options?: SubmitRunOptions,
): Promise<Run> {
  const body: ApiSchemas["RunSubmitRequest"] = {
    request_id: requestId,
    text,
    skill_ids: skillIds,
    input_file_ids: inputFileIds,
  };
  if (options?.branchId) {
    body.branch_id = options.branchId;
  }
  // 显式传入时才写入对应字段，精确区分 undefined（未传入）与 null / [] / string[] 三态。
  if (
    options &&
    "knowledgeBaseIds" in options &&
    options.knowledgeBaseIds !== undefined
  ) {
    body.knowledge_base_ids = options.knowledgeBaseIds;
  }
  if (
    options &&
    "modelProfileId" in options &&
    options.modelProfileId !== undefined
  ) {
    body.model_profile_id = options.modelProfileId;
  }
  return apiPost("/api/v1/sessions/{session_id}/runs", {
    body,
    params: { path: { session_id: sessionId } },
  });
}

export function cancelRun(sessionId: string, runId: string): Promise<Run> {
  return apiPost("/api/v1/sessions/{session_id}/runs/{run_id}/cancel", {
    params: { path: { run_id: runId, session_id: sessionId } },
  });
}

export function retryRun(
  sessionId: string,
  runId: string,
  requestId: string,
): Promise<Run> {
  return apiPost("/api/v1/sessions/{session_id}/runs/{run_id}/retry", {
    body: {
      confirm_unknown: true,
      request_id: requestId,
    },
    params: { path: { run_id: runId, session_id: sessionId } },
  });
}

export interface PendingInteractionSubmitRequest {
  request_id: string;
  approvals?: Array<{
    call_id: string;
    decision: "approve" | "reject";
    expected_script_sha256?: string | null;
  }>;
  inputs?: Array<{
    input_request_id: string;
    text: string;
  }>;
}

export async function submitRunInteractions(
  sessionId: string,
  runId: string,
  body: PendingInteractionSubmitRequest,
): Promise<Run> {
  const run = await getRun(sessionId, runId);
  const pending = run.pending_interactions ?? [];
  for (const item of body.approvals ?? []) {
    const match = pending.find(
      (entry) =>
        entry.approval_payload?.call_id === item.call_id ||
        entry.protocol_tool_call_id === item.call_id,
    );
    const payload = match?.approval_payload as
      | { ticket_id?: string }
      | null
      | undefined;
    const ticketId = payload?.ticket_id ?? match?.id ?? item.call_id;
    await submitApprovalDecision(ticketId, {
      action: item.decision === "approve" ? "APPROVE" : "REJECT",
      request_id: `${body.request_id}:${item.call_id}`,
    });
  }
  for (const item of body.inputs ?? []) {
    const match = pending.find(
      (entry) =>
        entry.input_payload?.input_request_id === item.input_request_id ||
        entry.id === item.input_request_id,
    );
    const ticketId = match?.id ?? item.input_request_id;
    await submitApprovalDecision(ticketId, {
      action: "APPROVE",
      answer: item.text,
      request_id: `${body.request_id}:${item.input_request_id}`,
    });
  }
  return getRun(sessionId, runId);
}

export function listRunToolCalls(
  sessionId: string,
  runId: string,
  afterOrdinal = 0,
  limit = 100,
): Promise<RunToolCallListResponse> {
  return apiGet("/api/v1/sessions/{session_id}/runs/{run_id}/tool-calls", {
    params: {
      path: { run_id: runId, session_id: sessionId },
      query: { after_ordinal: afterOrdinal, limit },
    },
  });
}

export function getRunToolCall(
  sessionId: string,
  runId: string,
  callId: string,
): Promise<RunToolCallDetail> {
  return apiGet(
    "/api/v1/sessions/{session_id}/runs/{run_id}/tool-calls/{call_id}",
    {
      params: {
        path: { call_id: callId, run_id: runId, session_id: sessionId },
      },
    },
  );
}

export function runStreamUrl(sessionId: string, runId: string): string {
  return `${API_PREFIX}/sessions/${encodeURIComponent(
    sessionId,
  )}/runs/${encodeURIComponent(runId)}/stream`;
}
