import type { ApiSchemas } from "../../shared/api/client";

// 直连 OpenAPI 对话消息、Run 状态机与工具调用契约。
export type MessageRole = ApiSchemas["ConversationRole"];
export type MessageStatus = ApiSchemas["MessageStatus"];
export type RunStatus = ApiSchemas["RunStatus"];
export type ToolKind = ApiSchemas["ToolKind"];
export type ToolOutcomeStatus = ApiSchemas["ToolOutcomeStatus"];
export type ToolResultStatus = ApiSchemas["ToolResultStatus"];

export type TextMessagePart = ApiSchemas["TextPartResponse"];
export type FileRefMessagePart = ApiSchemas["FileRefPartResponse"];
export type ToolCallMessagePart = ApiSchemas["ToolCallPartResponse"];
export type ToolResultMessagePart = ApiSchemas["ToolResultPartResponse"];
export type ConversationMessagePart = ApiSchemas["MessagePartResponse"];
export type ConversationMessage = ApiSchemas["ConversationMessageResponse"];
export type ConversationMessagePage =
  ApiSchemas["ConversationMessageListResponse"];

export type RunUsage = ApiSchemas["RunUsageResponse"];
export type PendingInteractionType = ApiSchemas["PendingInteractionType"];
export type PendingInputPayload = ApiSchemas["PendingInputPayloadResponse"];
export type RunPendingInteraction = ApiSchemas["RunPendingInteractionResponse"];
export type ToolApprovalDecisionItem = ApiSchemas["ToolApprovalDecisionItem"];
export type UserInputAnswerItem = ApiSchemas["UserInputAnswerItem"];
export type { PendingInteractionSubmitRequest as RunInteractionsSubmitRequest } from "./api";
export type FormattedToolArgument = ApiSchemas["FormattedToolArgumentResponse"];
export type RunPendingApproval = ApiSchemas["RunPendingToolApprovalResponse"];
export type SafeSkillInputFile = ApiSchemas["SafeSkillInputFileResponse"];
export type SkillParameterSummaryItem =
  ApiSchemas["SkillParameterSummaryItemResponse"];
export type SafeSkillApprovalProjection =
  ApiSchemas["SafeSkillApprovalProjectionResponse"];
export type SafeSandboxApprovalProjection =
  ApiSchemas["SafeSandboxApprovalProjectionResponse"];
export type Run = ApiSchemas["RunResponse"];
export type RunListResponse = ApiSchemas["RunListResponse"];
export type RunToolOutcome = ApiSchemas["RunToolOutcomeResponse"];
export type RunToolCallSummary = ApiSchemas["RunToolCallSummaryResponse"];
export type RunToolCallDetail = ApiSchemas["RunToolCallDetailResponse"];
export type RunToolCallListResponse = ApiSchemas["RunToolCallListResponse"];

export const BUILTIN_TOOL_DISPLAY_NAMES: Record<string, string> = {
  builtin_dispatch_subagents: "协调协作助手",
  builtin_knowledge_search: "查阅企业知识库",
  builtin_request_user_input: "请求补充信息",
  builtin_sandbox_execute: "沙盒执行脚本",
  builtin_memory_save: "记录长期记忆",
  builtin_session_file_list: "查看会话文件",
  builtin_session_file_read: "读取会话文件",
  builtin_skill_execute: "执行技能脚本",
  builtin_skill_load: "加载技能指南",
  builtin_skill_read_resource: "读取技能资源",
  dispatch_subagents: "协调协作助手",
  knowledge_search: "查阅企业知识库",
  list_session_files: "查看会话文件",
  read_session_file: "读取会话文件",
  request_user_input: "请求补充信息",
  sandbox_execute: "沙盒执行脚本",
  memory_save: "记录长期记忆",
  skill_execute: "执行技能脚本",
  skill_load: "加载技能指南",
  skill_read_resource: "读取技能资源",
};

function pickSafeExplicitDisplayName(
  candidate: string | null | undefined,
  functionName: string,
): string | null {
  const trimmed = candidate?.trim();
  if (!trimmed) {
    return null;
  }
  const normalized = trimmed.toLowerCase();
  // 纵深防御：若服务端/历史载荷中的 display_name 等同底层 function_name 或以 mcp__ 开头，视为无效别名并走安全兜底。
  if (
    normalized === functionName.trim().toLowerCase() ||
    normalized.startsWith("mcp__")
  ) {
    return null;
  }
  return trimmed;
}

/**
 * 解析普通用户可见的工具展示名称：
 * 优先采用管理员/服务端下发的有效业务展示名，其次匹配内置工具中文映射；
 * 若仍无名称且属于 MCP 工具（tool_kind === "mcp" 或 function_name 以 mcp__ 开头），
 * 兜底显示「业务工具操作」，防止向普通用户暴露底层 mcp__xxxx 标识。
 */
export function resolveToolDisplayName(
  tool: {
    display_name?: string | null;
    function_name: string;
    tool_id?: string | null;
    tool_kind?: ToolKind | null;
  },
  fallbackDisplayName?: string | null,
): string {
  const explicit =
    pickSafeExplicitDisplayName(tool.display_name, tool.function_name) ??
    pickSafeExplicitDisplayName(fallbackDisplayName, tool.function_name);
  if (explicit) {
    return explicit;
  }
  if (tool.tool_id && Object.hasOwn(BUILTIN_TOOL_DISPLAY_NAMES, tool.tool_id)) {
    return BUILTIN_TOOL_DISPLAY_NAMES[tool.tool_id];
  }
  const normalized = tool.function_name.toLowerCase();
  if (Object.hasOwn(BUILTIN_TOOL_DISPLAY_NAMES, normalized)) {
    return BUILTIN_TOOL_DISPLAY_NAMES[normalized];
  }
  if (tool.tool_kind === "mcp" || normalized.startsWith("mcp__")) {
    return "业务工具操作";
  }
  return tool.function_name;
}

export type ReasoningRound = ApiSchemas["ReasoningRound"];

export const ACTIVE_RUN_STATUSES: ReadonlySet<RunStatus> = new Set([
  "queued",
  "running",
  "waiting_for_user_action",
  "cancelling",
]);

export const RUN_STATUS_LABELS: Record<RunStatus, string> = {
  queued: "排队中",
  running: "运行中",
  waiting_for_user_action: "等待处理",
  cancelling: "正在取消",
  completed: "已完成",
  failed: "失败",
  cancelled: "已取消",
};

export function isActiveRunStatus(status: RunStatus | null | undefined): boolean {
  return status ? ACTIVE_RUN_STATUSES.has(status) : false;
}

export function isTerminalRunStatus(
  status: RunStatus | null | undefined,
): status is "completed" | "failed" | "cancelled" {
  return status === "completed" || status === "failed" || status === "cancelled";
}

export function isSkillTool(
  functionName: string,
  toolId: string | null = null,
): boolean {
  const normalized = functionName.toLowerCase();
  return (
    toolId === "builtin_skill_execute" ||
    toolId === "builtin_skill_load" ||
    toolId === "builtin_skill_read_resource" ||
    normalized === "skill_execute" ||
    normalized === "skill_load" ||
    normalized === "skill_read_resource" ||
    normalized.endsWith("_skill_execute") ||
    normalized.endsWith("_skill_load") ||
    normalized.endsWith("_skill_read_resource")
  );
}

export function isSandboxTool(
  functionName: string,
  toolId: string | null = null,
): boolean {
  const normalized = functionName.toLowerCase();
  return (
    toolId === "builtin_sandbox_execute" ||
    normalized === "sandbox_execute" ||
    normalized === "builtin_sandbox_execute"
  );
}

function isCancellationStatus(status: RunStatus): boolean {
  return status === "cancelling" || status === "cancelled";
}

export function runResultIsStale(candidate: Run, current: Run): boolean {
  if (candidate.id !== current.id) {
    return false;
  }
  // 同一 Run 一旦进入取消态，不能再由迟到的审批/回答投影回退。
  if (
    isCancellationStatus(current.status) &&
    !isCancellationStatus(candidate.status)
  ) {
    return true;
  }
  return Date.parse(candidate.updated_at) < Date.parse(current.updated_at);
}

export function selectRunProjection(
  currentRunId: string | null,
  latestRun: Run | null,
  runDetail: Run | null,
): Run | null {
  const candidates = [runDetail, latestRun].filter(
    (candidate): candidate is Run =>
      Boolean(candidate && candidate.id === currentRunId),
  );
  return candidates.reduce<Run | null>((current, candidate) => {
    if (!current) {
      return candidate;
    }
    const currentTerminal = isTerminalRunStatus(current.status);
    const candidateTerminal = isTerminalRunStatus(candidate.status);
    if (candidateTerminal !== currentTerminal) {
      return candidateTerminal ? candidate : current;
    }
    return Date.parse(candidate.updated_at) > Date.parse(current.updated_at)
      ? candidate
      : current;
  }, null);
}

export function messageText(message: ConversationMessage): string {
  return message.parts
    .filter((part): part is TextMessagePart => part.type === "text")
    .map((part) => part.text)
    .join("");
}
