import { useInfiniteQuery, type InfiniteData, type QueryKey } from "@tanstack/react-query";
import {
  AlertCircle,
  ArrowRight,
  CheckCircle2,
  ChevronDown,
  Loader2,
  XCircle,
} from "lucide-react";
import { memo, useEffect, useMemo, useRef, useState } from "react";

import type { ApiSchemas } from "../../shared/api/client";
import {
  Collapsible,
  CollapsibleContent,
  CollapsibleTrigger,
  cn,
} from "../../shared/ui";
import type { FilePreviewTarget } from "../files/model";
import { listRunReasoning } from "./api";
import { useRunToolCalls } from "./hooks";
import {
  InterleavedRunTimeline,
  isDispatchSubagentsCall,
} from "./InterleavedRunTimeline";
import {
  extractContextCompressionProgress,
  isActiveRunStatus,
  isTerminalRunStatus,
  resolveToolDisplayName,
  type ReasoningRound,
  type Run,
  type RunEvent,
  type RunStatus,
  type RunToolCallSummary,
  type SubagentTaskSummary,
} from "./model";
import { chatKeys } from "./queryKeys";
import type { ReasoningDisclosure } from "./ReasoningAccordion";
import {
  formatDurationMs,
  isTerminalToolStatus,
  ToolStepRow,
} from "./ToolStepRow";

export { ToolStepRow };

function computeRunDurationMs(
  run: Run,
  toolCalls: RunToolCallSummary[],
): number | null {
  if (run.first_started_at && run.finished_at) {
    const start = Date.parse(run.first_started_at);
    const end = Date.parse(run.finished_at);
    if (!Number.isNaN(start) && !Number.isNaN(end) && end >= start) {
      return end - start;
    }
  }
  const durations = toolCalls
    .map((call) => call.duration_ms)
    .filter((value): value is number => value !== null && value >= 0);
  if (durations.length === 0) {
    return null;
  }
  return durations.reduce((sum, value) => sum + value, 0);
}

function formatActiveSubagentSummary(
  subagentTasks: readonly SubagentTaskSummary[],
): string {
  const total = subagentTasks.length;
  if (total === 0) {
    return "正在协调协作任务…";
  }
  let completed = 0;
  let running = 0;
  let failed = 0;
  for (const task of subagentTasks) {
    if (task.status === "completed") {
      completed++;
    } else if (task.status === "failed") {
      failed++;
    } else if (isActiveRunStatus(task.status)) {
      running++;
    }
  }
  const details: string[] = [`已完成 ${completed}/${total}`];
  if (running > 0) {
    details.push(`${running} 个运行中`);
  }
  if (failed > 0) {
    details.push(`${failed} 个失败`);
  }
  return `正在协调协作任务（${details.join(" · ")}）`;
}

export interface ExecutionProgressAccordionProps {
  disclosure?: ReasoningDisclosure;
  hasAnswerText?: boolean;
  hasReasoning?: boolean;
  liveReasoningRounds?: readonly ReasoningRound[];
  onJumpToSubagentInput?: (subRunId: string) => void;
  onPreviewFile?: (target: FilePreviewTarget) => void;
  onSelectSubagentTask?: (subRunId: string) => void;
  run: Run | null;
  runEvents?: readonly RunEvent[];
  selectedSubRunId?: string | null;
  sessionId: string;
  status: RunStatus | null;
  subagentTasks: SubagentTaskSummary[];
  workflowNodeSteps?: readonly WorkflowNodeStep[];
}

const EMPTY_REASONING_ROUNDS: readonly ReasoningRound[] = [];
const EMPTY_RUN_EVENTS: readonly RunEvent[] = [];

const BUILTIN_CONVERSATION_NODE_IDS = new Set([
  "llm",
  "tool",
  "tools",
  "context_compact",
  "subagent",
]);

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

export function extractWorkflowNodeSteps(
  runEvents: readonly RunEvent[],
): WorkflowNodeStep[] {
  const order: string[] = [];
  const statuses = new Map<string, WorkflowNodeStepStatus>();
  for (const event of runEvents) {
    let nextStatus: WorkflowNodeStepStatus | null = null;
    if (event.type === "node_started") {
      nextStatus = "running";
    } else if (event.type === "node_completed") {
      nextStatus = "completed";
    } else if (event.type === "node_interrupted") {
      nextStatus = "interrupted";
    } else if (event.type === "node_failed") {
      nextStatus = "failed";
    }
    if (!nextStatus) {
      continue;
    }
    const rawNodeId = event.payload.node_id;
    if (typeof rawNodeId !== "string") {
      continue;
    }
    const nodeId = rawNodeId.trim();
    if (!nodeId || BUILTIN_CONVERSATION_NODE_IDS.has(nodeId)) {
      continue;
    }
    if (!statuses.has(nodeId)) {
      order.push(nodeId);
    }
    statuses.set(nodeId, nextStatus);
  }
  return order.map((nodeId) => ({
    nodeId,
    status: statuses.get(nodeId) ?? "running",
  }));
}

/**
 * 去工程化的消息内折叠进度与思考时间线（统一呈现思考轮次、工具步骤与按轮次内联归组的协作任务）：
 * - 运行态：品牌绿轻脉冲指示点 + 业务化当前步骤/协作进度文案；
 * - 完成态：自动收起为单行紧凑摘要（步骤数 · 工具业务名 · 耗时），按需展开按轮次交错的时间线；
 * - 所有步骤详情、思考轮次与子智能体详情均按需懒加载，技能工具严格坚守 SafeSkillProjection 安全门禁。
 */
export const ExecutionProgressAccordion = memo(function ExecutionProgressAccordion({
  disclosure,
  hasAnswerText = false,
  hasReasoning = false,
  liveReasoningRounds = EMPTY_REASONING_ROUNDS,
  onJumpToSubagentInput,
  onPreviewFile,
  onSelectSubagentTask,
  run,
  runEvents = EMPTY_RUN_EVENTS,
  selectedSubRunId = null,
  sessionId,
  status,
  subagentTasks,
  workflowNodeSteps,
}: ExecutionProgressAccordionProps) {
  const isActive = isActiveRunStatus(status);
  const isTerminal = isTerminalRunStatus(status);
  const compressionProgress = useMemo(
    () => extractContextCompressionProgress(runEvents),
    [runEvents],
  );

  const callsQuery = useRunToolCalls(sessionId, run?.id ?? null, Boolean(run?.id));
  const toolCalls = useMemo(() => {
    const flattened = (callsQuery.data?.pages ?? []).flatMap(
      (page) => page.items,
    );
    return Array.from(
      new Map(flattened.map((item) => [item.ordinal, item])).values(),
    ).sort((left, right) => left.ordinal - right.ordinal);
  }, [callsQuery.data?.pages]);

  const approvalDisplayNames = useMemo(() => {
    const map = new Map<string, string>();
    for (const approval of run?.pending_approvals ?? []) {
      if (approval.display_name?.trim()) {
        map.set(approval.call_id, approval.display_name.trim());
      }
    }
    return map;
  }, [run?.pending_approvals]);

  const matchedDispatchProtocolIds = useMemo(() => {
    const ids = new Set<string>();
    for (const task of subagentTasks) {
      if (task.parent_protocol_tool_call_id) {
        ids.add(task.parent_protocol_tool_call_id);
      }
    }
    return ids;
  }, [subagentTasks]);

  const nonSubagentToolCalls = useMemo(
    () =>
      toolCalls.filter(
        (call) =>
          !(
            isDispatchSubagentsCall(call) &&
            matchedDispatchProtocolIds.has(call.protocol_tool_call_id)
          ),
      ),
    [matchedDispatchProtocolIds, toolCalls],
  );

  const workflowNodes = useMemo(
    () =>
      workflowNodeSteps && workflowNodeSteps.length > 0
        ? workflowNodeSteps
        : extractWorkflowNodeSteps(runEvents),
    [runEvents, workflowNodeSteps],
  );
  const hasSteps = toolCalls.length > 0 || subagentTasks.length > 0;
  const effectiveHasReasoning = Boolean(run?.has_reasoning || hasReasoning);
  const hasLiveReasoning = isActive && liveReasoningRounds.length > 0;

  // 活跃协作态或回答正文尚未开始前的活跃思考态默认展开；已完成历史任务默认收起。
  const [manualOpen, setManualOpen] = useState(
    () =>
      (isActive && subagentTasks.length > 0) ||
      (isActive && !hasAnswerText && hasLiveReasoning),
  );
  const effectiveOpen = disclosure?.open ?? manualOpen;
  const prevStatusRef = useRef<RunStatus | null>(status);
  const prevRunIdRef = useRef<string | null>(run?.id ?? null);
  const prevHasAnswerRef = useRef(hasAnswerText);

  const reasoningQuery = useInfiniteQuery<
    ApiSchemas["ReasoningPage"],
    Error,
    InfiniteData<ApiSchemas["ReasoningPage"]>,
    QueryKey,
    number
  >({
    enabled: Boolean(run?.id && effectiveHasReasoning && (effectiveOpen || isActive)),
    getNextPageParam: (page) => page.next_after_round ?? undefined,
    initialPageParam: 0,
    queryFn: ({ pageParam }) => listRunReasoning(sessionId, run?.id ?? "", pageParam),
    queryKey: chatKeys.reasoning(sessionId, run?.id ?? ""),
  });

  const mergedReasoningRounds = useMemo(() => {
    const map = new Map<number, ReasoningRound>();
    if (isActive) {
      for (const round of liveReasoningRounds) {
        map.set(round.round_no, round);
      }
    }
    for (const page of reasoningQuery.data?.pages ?? []) {
      for (const round of page.items) {
        map.set(round.round_no, round);
      }
    }
    return Array.from(map.values()).sort((left, right) => left.round_no - right.round_no);
  }, [isActive, liveReasoningRounds, reasoningQuery.data?.pages]);

  const hasAnyReasoning = effectiveHasReasoning || mergedReasoningRounds.length > 0;

  useEffect(() => {
    const prevRunId = prevRunIdRef.current;
    const prevStatus = prevStatusRef.current;
    const prevHasAnswer = prevHasAnswerRef.current;
    prevRunIdRef.current = run?.id ?? null;
    prevStatusRef.current = status;
    prevHasAnswerRef.current = hasAnswerText;

    // 切换到新 Run 时重置折叠态；活跃任务进入终态时自动收起为单行紧凑摘要。
    if (prevRunId !== (run?.id ?? null)) {
      setManualOpen(
        (isActive && subagentTasks.length > 0) ||
          (isActive && !hasAnswerText && hasLiveReasoning),
      );
      return;
    }
    if (isActiveRunStatus(prevStatus) && isTerminalRunStatus(status)) {
      setManualOpen(false);
      disclosure?.setOpen(false);
      return;
    }
    if (
      disclosure?.open === undefined &&
      isActive &&
      !prevHasAnswer &&
      hasAnswerText &&
      subagentTasks.length === 0
    ) {
      setManualOpen(false);
    }
  }, [
    disclosure?.open,
    hasAnswerText,
    hasLiveReasoning,
    isActive,
    run?.id,
    status,
    subagentTasks.length,
  ]);

  useEffect(() => {
    // 运行中首次派发出子智能体任务，或在回答正文出现前收到流式思考时自动展开。
    if (disclosure?.open !== undefined) {
      return;
    }
    if (isActive && (subagentTasks.length > 0 || (!hasAnswerText && hasLiveReasoning))) {
      setManualOpen(true);
    }
  }, [disclosure?.open, hasAnswerText, hasLiveReasoning, isActive, subagentTasks.length]);

  // 无 Run 或非活跃且无任何工具/协作步骤时：
  // - completed 纯对话交给 ChatMessageRow 内嵌 ReasoningAccordion 处理；
  // - failed/cancelled 若也无思考内容则静默隐藏。
  if (
    !run ||
    !status ||
    (!isActive &&
      !hasSteps &&
      workflowNodes.length === 0 &&
      (status === "completed" || !hasAnyReasoning))
  ) {
    return null;
  }

  const stepNames = nonSubagentToolCalls.map((call) =>
    resolveToolDisplayName(call, approvalDisplayNames.get(call.id)),
  );
  const activeCalls = nonSubagentToolCalls.filter(
    (call) => !isTerminalToolStatus(call.status),
  );

  let summaryText: string;
  if (!hasSteps && hasAnyReasoning) {
    summaryText = "思考过程";
  } else if (isActive) {
    if (status === "cancelling") {
      summaryText = "正在停止当前任务…";
    } else if (
      status === "waiting_for_user_action" ||
      (run.pending_subagent_approvals?.length ?? 0) > 0 ||
      (run.pending_subagent_inputs?.length ?? 0) > 0
    ) {
      const firstApproval =
        run.pending_approvals?.[0] ?? run.pending_subagent_approvals?.[0];
      const hasInputs =
        Boolean(run.pending_input) ||
        (run.pending_interactions?.some((item) => item.type === "user_input") ??
          false) ||
        (run.pending_subagent_inputs?.length ?? 0) > 0;
      const approvalName = firstApproval
        ? resolveToolDisplayName(firstApproval)
        : null;
      summaryText =
        approvalName && hasInputs
          ? `等待确认操作「${approvalName}」并补充信息…`
          : approvalName
            ? `等待确认操作「${approvalName}」`
            : hasInputs
              ? "等待补充信息…"
              : "等待处理…";
    } else if (
      status === "waiting_for_subagents" ||
      subagentTasks.some((task) => isActiveRunStatus(task.status))
    ) {
      summaryText = formatActiveSubagentSummary(subagentTasks);
    } else if (activeCalls.length === 1) {
      const singleActive = activeCalls[0];
      const activeName = resolveToolDisplayName(
        singleActive,
        approvalDisplayNames.get(singleActive.id),
      );
      summaryText =
        activeName === "查阅企业知识库"
          ? "正在查阅企业知识库…"
          : `正在调用「${activeName}」…`;
    } else if (activeCalls.length > 1) {
      const uniqueNames: string[] = [];
      for (const call of activeCalls) {
        const displayName = resolveToolDisplayName(
          call,
          approvalDisplayNames.get(call.id),
        );
        if (!uniqueNames.includes(displayName)) {
          uniqueNames.push(displayName);
        }
      }
      if (uniqueNames.length === 1) {
        summaryText = `正在并行调用 ${activeCalls.length} 个「${uniqueNames[0]}」…`;
      } else if (activeCalls.length === 2) {
        summaryText = `正在并行调用「${uniqueNames[0]}」「${uniqueNames[1]}」…`;
      } else {
        summaryText = `正在并行调用「${uniqueNames[0]}」「${uniqueNames[1]}」等 ${activeCalls.length} 个工具…`;
      }
    } else if (status === "queued") {
      summaryText = "任务排队中，即将开始处理…";
    } else if (compressionProgress?.status === "compressing") {
      summaryText = "正在整理上下文…";
    } else if (nonSubagentToolCalls.length > 0) {
      summaryText = `已执行 ${nonSubagentToolCalls.length} 个步骤，正在整理回复…`;
    } else {
      summaryText = "正在思考与生成回复…";
    }
  } else {
    const totalSteps = nonSubagentToolCalls.length + subagentTasks.length;
    const previewNames: string[] = [];
    for (const name of stepNames) {
      if (previewNames.length < 3 && !previewNames.includes(name)) {
        previewNames.push(name);
      }
    }
    if (subagentTasks.length > 0 && previewNames.length < 3) {
      previewNames.push(`${subagentTasks.length} 个协作任务`);
    }
    const durationText = formatDurationMs(computeRunDurationMs(run, toolCalls));
    const compressionSuffix =
      compressionProgress?.status === "completed"
        ? compressionProgress.fallbackUsed
          ? " · 已自动裁剪上下文"
          : compressionProgress.tokensBefore !== null &&
              compressionProgress.tokensAfter !== null
            ? ` · 已压缩上下文（${compressionProgress.tokensBefore.toLocaleString("en-US")} → ${compressionProgress.tokensAfter.toLocaleString("en-US")} tokens）`
            : " · 已压缩上下文"
        : "";
    const prefix =
      status === "completed"
        ? `已完成 ${totalSteps} 个步骤`
        : status === "failed"
          ? `已执行 ${totalSteps} 个步骤（中途失败）`
          : `已执行 ${totalSteps} 个步骤（已取消）`;
    summaryText =
      [
        prefix,
        previewNames.length > 0 ? previewNames.join("、") : null,
        durationText,
      ]
        .filter(Boolean)
        .join(" · ") + compressionSuffix;
  }

  const canExpand = hasSteps || hasAnyReasoning || callsQuery.isError;
  const handleOpenChange = (nextOpen: boolean) => {
    setManualOpen(nextOpen);
    disclosure?.setOpen(nextOpen);
  };

  return (
    <section
      aria-label="执行进度"
      className="rounded-xl border border-border-subtle bg-subtle/60"
    >
      <Collapsible onOpenChange={handleOpenChange} open={canExpand ? effectiveOpen : false}>
        <CollapsibleTrigger asChild>
          <button
            aria-expanded={canExpand ? effectiveOpen : undefined}
            className={cn(
              "flex w-full items-center justify-between gap-3 rounded-xl px-3.5 py-2.5 text-left transition-colors",
              canExpand
                ? "hover:bg-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring-focus"
                : "cursor-default",
            )}
            data-compact-control="true"
            disabled={!canExpand}
            type="button"
          >
            <span className="flex min-w-0 flex-1 items-center gap-2.5">
              {isActive ? (
                <span
                  aria-hidden="true"
                  className={cn(
                    "h-2 w-2 shrink-0 rounded-full animate-pulse motion-reduce:animate-none",
                    status === "waiting_for_user_action" ||
                      (run.pending_subagent_approvals?.length ?? 0) > 0 ||
                      (run.pending_subagent_inputs?.length ?? 0) > 0
                      ? "bg-warning"
                      : "bg-brand-hover",
                  )}
                />
              ) : status === "completed" ? (
                <CheckCircle2
                  aria-hidden="true"
                  className="h-4 w-4 shrink-0 text-success"
                />
              ) : status === "failed" ? (
                <AlertCircle
                  aria-hidden="true"
                  className="h-4 w-4 shrink-0 text-danger"
                />
              ) : (
                <XCircle
                  aria-hidden="true"
                  className="h-4 w-4 shrink-0 text-text-tertiary"
                />
              )}

              <span className="truncate text-xs font-medium text-text-secondary">
                {summaryText}
              </span>
            </span>

            {canExpand ? (
              <span className="inline-flex shrink-0 items-center gap-1 text-[11px] text-text-tertiary">
                <span>{effectiveOpen ? "收起" : "展开"}</span>
                <ChevronDown
                  aria-hidden="true"
                  className={cn(
                    "h-3.5 w-3.5 transition-transform duration-150",
                    effectiveOpen && "rotate-180",
                  )}
                />
              </span>
            ) : isActive && !isTerminal ? (
              <Loader2
                aria-hidden="true"
                className="h-3.5 w-3.5 shrink-0 animate-spin text-text-tertiary motion-reduce:animate-none"
              />
            ) : null}
          </button>
        </CollapsibleTrigger>

        {workflowNodes.length > 0 ? (
          <div
            aria-label="工作流节点进度"
            className="flex flex-wrap items-center gap-1.5 border-t border-border-subtle px-3.5 py-2 text-[11px]"
          >
            {workflowNodes.map((step, index) => (
              <span className="inline-flex items-center gap-1.5" key={step.nodeId}>
                {index > 0 ? (
                  <ArrowRight
                    aria-hidden="true"
                    className="h-3 w-3 shrink-0 text-text-tertiary"
                  />
                ) : null}
                <span
                  className={cn(
                    "inline-flex items-center gap-1 rounded-full border px-2 py-0.5 font-medium",
                    step.status === "completed"
                      ? "border-success/30 bg-success/10 text-success"
                      : step.status === "running"
                        ? "border-brand-border bg-brand-subtle text-brand"
                        : step.status === "interrupted"
                          ? "border-warning-border bg-warning-bg text-warning"
                          : "border-danger-border bg-danger-bg text-danger",
                  )}
                  data-workflow-node-status={step.status}
                >
                  {step.status === "completed" ? (
                    <CheckCircle2 aria-hidden="true" className="h-3 w-3 shrink-0" />
                  ) : step.status === "running" ? (
                    <Loader2
                      aria-hidden="true"
                      className="h-3 w-3 shrink-0 animate-spin motion-reduce:animate-none"
                    />
                  ) : step.status === "interrupted" ? (
                    <AlertCircle aria-hidden="true" className="h-3 w-3 shrink-0" />
                  ) : (
                    <XCircle aria-hidden="true" className="h-3 w-3 shrink-0" />
                  )}
                  <span>{step.nodeId}</span>
                  {step.status === "interrupted" ? <span>· 待审阅</span> : null}
                </span>
              </span>
            ))}
          </div>
        ) : null}

        {canExpand ? (
          <CollapsibleContent>
            <div className="space-y-3 border-t border-border-subtle px-3.5 py-3">
              <InterleavedRunTimeline
                approvalDisplayNames={approvalDisplayNames}
                hasNextReasoningPage={Boolean(reasoningQuery.hasNextPage)}
                hasNextToolCallsPage={Boolean(callsQuery.hasNextPage)}
                isActive={isActive}
                isFetchingNextToolCallsPage={callsQuery.isFetchingNextPage}
                isFetchingReasoning={reasoningQuery.isFetching}
                isReasoningError={reasoningQuery.isError}
                isReasoningPending={effectiveHasReasoning && reasoningQuery.isPending}
                isToolCallsError={callsQuery.isError}
                onFetchNextReasoningPage={() => void reasoningQuery.fetchNextPage()}
                onFetchNextToolCallsPage={() => void callsQuery.fetchNextPage()}
                onJumpToSubagentInput={onJumpToSubagentInput}
                onPreviewFile={onPreviewFile}
                onRefetchReasoning={() => void reasoningQuery.refetch()}
                onRefetchToolCalls={() => void callsQuery.refetch()}
                onSelectSubagentTask={onSelectSubagentTask}
                reasoningRounds={mergedReasoningRounds}
                runId={run.id}
                selectedSubRunId={selectedSubRunId}
                sessionId={sessionId}
                subagentTasks={subagentTasks}
                toolCalls={toolCalls}
              />
            </div>
          </CollapsibleContent>
        ) : null}
      </Collapsible>
    </section>
  );
});
