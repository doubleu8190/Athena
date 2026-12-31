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
import { InterleavedRunTimelineCore } from "./InterleavedRunTimelineCore";
import {
  isActiveRunStatus,
  isTerminalRunStatus,
  resolveToolDisplayName,
  type ReasoningRound,
  type Run,
  type RunStatus,
  type RunToolCallSummary,
} from "./model";
import { chatKeys } from "./queryKeys";
import type { ReasoningDisclosure } from "./ReasoningAccordion";
import {
  formatDurationMs,
  isTerminalToolStatus,
  ToolStepRow,
} from "./ToolStepRow";
import type { WorkflowNodeStep } from "./runStream";

export { ToolStepRow };
export type { WorkflowNodeStep };

function computeRunDurationMs(
  run: Run,
  toolCalls: RunToolCallSummary[],
): number | null {
  if (run.started_at && run.finished_at) {
    const start = Date.parse(run.started_at);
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

export interface ExecutionProgressAccordionProps {
  disclosure?: ReasoningDisclosure;
  hasAnswerText?: boolean;
  hasReasoning?: boolean;
  liveReasoningRounds?: readonly ReasoningRound[];
  onPreviewFile?: (target: FilePreviewTarget) => void;
  run: Run | null;
  sessionId: string;
  status: RunStatus | null;
  workflowNodeSteps?: readonly WorkflowNodeStep[];
}

const EMPTY_REASONING_ROUNDS: readonly ReasoningRound[] = [];

/**
 * 去工程化的消息内折叠进度与思考时间线：
 * - 运行态：品牌绿轻脉冲指示点 + 业务化当前步骤文案；
 * - 完成态：自动收起为单行紧凑摘要（步骤数 · 工具业务名 · 耗时），按需展开按轮次交错的时间线。
 */
export const ExecutionProgressAccordion = memo(function ExecutionProgressAccordion({
  disclosure,
  hasAnswerText = false,
  hasReasoning = false,
  liveReasoningRounds = EMPTY_REASONING_ROUNDS,
  onPreviewFile,
  run,
  sessionId,
  status,
  workflowNodeSteps = [],
}: ExecutionProgressAccordionProps) {
  const isActive = isActiveRunStatus(status);
  const isTerminal = isTerminalRunStatus(status);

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
    for (const interaction of run?.pending_interactions ?? []) {
      const approval = interaction.approval_payload;
      if (approval) {
        const displayName = resolveToolDisplayName({
          function_name: approval.function_name,
          tool_kind: approval.tool_kind,
        });
        if (displayName.trim()) {
          map.set(approval.call_id, displayName.trim());
        }
      }
    }
    return map;
  }, [run?.pending_interactions]);

  const workflowNodes = workflowNodeSteps;
  const hasSteps = toolCalls.length > 0;
  const hasLiveReasoning = isActive && liveReasoningRounds.length > 0;

  const [manualOpen, setManualOpen] = useState(
    () => isActive && !hasAnswerText && hasLiveReasoning,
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
    enabled: Boolean(run?.id && hasReasoning && (effectiveOpen || isActive)),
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

  const hasAnyReasoning =
    hasReasoning || mergedReasoningRounds.length > 0;

  useEffect(() => {
    const prevRunId = prevRunIdRef.current;
    const prevStatus = prevStatusRef.current;
    const prevHasAnswer = prevHasAnswerRef.current;
    prevRunIdRef.current = run?.id ?? null;
    prevStatusRef.current = status;
    prevHasAnswerRef.current = hasAnswerText;

    if (prevRunId !== (run?.id ?? null)) {
      setManualOpen(isActive && !hasAnswerText && hasLiveReasoning);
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
      hasAnswerText
    ) {
      setManualOpen(false);
    }
  }, [
    disclosure,
    hasAnswerText,
    hasLiveReasoning,
    isActive,
    run?.id,
    status,
  ]);

  useEffect(() => {
    if (disclosure?.open !== undefined) {
      return;
    }
    if (isActive && !hasAnswerText && hasLiveReasoning) {
      setManualOpen(true);
    }
  }, [disclosure?.open, hasAnswerText, hasLiveReasoning, isActive]);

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

  const stepNames = toolCalls.map((call) =>
    resolveToolDisplayName(call, approvalDisplayNames.get(call.id)),
  );
  const activeCalls = toolCalls.filter(
    (call) => !isTerminalToolStatus(call.status),
  );

  let summaryText: string;
  if (!hasSteps && hasAnyReasoning) {
    summaryText = "思考过程";
  } else if (isActive) {
    if (status === "cancelling") {
      summaryText = "正在停止当前任务…";
    } else if (status === "waiting_for_user_action") {
      const pending = run.pending_interactions ?? [];
      const firstApproval = pending.find(
        (item) => item.type === "tool_approval",
      )?.approval_payload;
      const hasInputs = pending.some((item) => item.type === "user_input");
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
    } else if (toolCalls.length > 0) {
      summaryText = `已执行 ${toolCalls.length} 个步骤，正在整理回复…`;
    } else {
      summaryText = "正在思考与生成回复…";
    }
  } else {
    const totalSteps = toolCalls.length;
    const previewNames: string[] = [];
    for (const name of stepNames) {
      if (previewNames.length < 3 && !previewNames.includes(name)) {
        previewNames.push(name);
      }
    }
    const durationText = formatDurationMs(computeRunDurationMs(run, toolCalls));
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
        .join(" · ");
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
                    status === "waiting_for_user_action"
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
              <InterleavedRunTimelineCore
                approvalDisplayNames={approvalDisplayNames}
                hasNextReasoningPage={Boolean(reasoningQuery.hasNextPage)}
                hasNextToolCallsPage={Boolean(callsQuery.hasNextPage)}
                isActive={isActive}
                isFetchingNextToolCallsPage={callsQuery.isFetchingNextPage}
                isFetchingReasoning={reasoningQuery.isFetching}
                isReasoningError={reasoningQuery.isError}
                isReasoningPending={hasReasoning && reasoningQuery.isPending}
                isToolCallsError={callsQuery.isError}
                onFetchNextReasoningPage={() => void reasoningQuery.fetchNextPage()}
                onFetchNextToolCallsPage={() => void callsQuery.fetchNextPage()}
                onPreviewFile={onPreviewFile}
                onRefetchReasoning={() => void reasoningQuery.refetch()}
                onRefetchToolCalls={() => void callsQuery.refetch()}
                reasoningRounds={mergedReasoningRounds}
                runId={run.id}
                sessionId={sessionId}
                toolCalls={toolCalls}
              />
            </div>
          </CollapsibleContent>
        ) : null}
      </Collapsible>
    </section>
  );
});
