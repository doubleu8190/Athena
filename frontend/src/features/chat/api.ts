import { apiGet, apiPost, type ApiSchemas } from "../../shared/api/client";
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
): Promise<ConversationMessagePage> {
  const query: { limit: number; before_sequence?: number } = { limit };
  if (beforeSequence !== undefined) {
    query.before_sequence = beforeSequence;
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
): Promise<RunListResponse> {
  return apiGet("/api/v1/sessions/{session_id}/runs", {
    params: {
      path: { session_id: sessionId },
      query: { cursor, limit },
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

export function submitRunInteractions(
  sessionId: string,
  runId: string,
  body: ApiSchemas["RunInteractionsSubmitRequest"],
): Promise<Run> {
  return apiPost(
    "/api/v1/sessions/{session_id}/runs/{run_id}/interactions/submit",
    {
      body: {
        request_id: body.request_id,
        approvals: (body.approvals ?? []).map((item) => {
          const normalized: ApiSchemas["ToolApprovalDecisionItem"] = {
            call_id: item.call_id,
            decision: item.decision,
          };
          if (item.expected_script_sha256 && item.expected_script_sha256.trim()) {
            normalized.expected_script_sha256 = item.expected_script_sha256.trim();
          }
          return normalized;
        }),
        inputs: (body.inputs ?? []).map((item) => ({
          input_request_id: item.input_request_id,
          text: item.text,
        })),
      },
      params: {
        path: {
          run_id: runId,
          session_id: sessionId,
        },
      },
    },
  );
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
