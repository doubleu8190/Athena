import { useInfiniteQuery, type InfiniteData, type QueryKey } from "@tanstack/react-query";
import {
  AlertCircle,
  ArrowUpRight,
  CheckCircle2,
  ChevronDown,
  Layers,
  XCircle,
} from "lucide-react";
import { useEffect, useMemo, useState } from "react";

import type { ApiSchemas } from "../../shared/api/client";
import { formatDateTime } from "../../shared/lib/format";
import { Badge, Button, InlineAlert, Skeleton, cn } from "../../shared/ui";
import { MarkdownContent } from "../../shared/ui/MarkdownContent";
import type { FilePreviewTarget } from "../files/model";
import { listRunReasoning } from "./api";
import { runFailureReason } from "./FailedRunCard";
import { useRunDetails, useRunToolCalls } from "./hooks";
import { InterleavedRunTimelineCore } from "./InterleavedRunTimelineCore";
import {
  isActiveRunStatus,
  type ReasoningRound,
  type RunStatus,
  type SubagentTaskSummary,
} from "./model";
import { chatKeys } from "./queryKeys";
import { formatDurationMs } from "./ToolStepRow";

function subagentStatusBadge(status: RunStatus): {
  label: string;
  variant: "brand" | "danger" | "info" | "neutral" | "success" | "warning";
} {
  switch (status) {
    case "completed":
      return { label: "已完成", variant: "success" };
    case "failed":
      return { label: "执行失败", variant: "danger" };
    case "cancelled":
      return { label: "已取消", variant: "neutral" };
    case "waiting_for_input":
      return { label: "等待补充", variant: "info" };
    case "waiting_for_approval":
      return { label: "等待确认", variant: "warning" };
    case "cancelling":
      return { label: "正在停止", variant: "warning" };
    case "queued":
      return { label: "排队中", variant: "neutral" };
    default:
      return { label: "进行中", variant: "brand" };
  }
}

function interactionStatusLabel(status: string): string {
  switch (status) {
    case "pending":
      return "待回答";
    case "answered":
      return "已回答";
    case "cancelled":
    case "closed":
      return "已关闭";
    default:
      return status;
  }
}

function resolveTaskActionLine(task: SubagentTaskSummary): string | null {
  const activeCount = task.active_tool_count ?? 0;
  const activeName = task.active_tool_display_name?.trim() || null;
  const completedCount = task.completed_tool_count ?? 0;
  const totalCount = task.total_tool_count ?? 0;
  const hasReasoning = Boolean(task.has_reasoning);

  let actionText: string | null = null;
  if (activeCount > 0) {
    if (activeName) {
      actionText =
        activeCount > 1
          ? `正在调用「${activeName}」等 ${activeCount} 个工具`
          : `正在调用「${activeName}」`;
    } else {
      actionText =
        activeCount > 1
          ? `正在调用 ${activeCount} 个工具…`
          : "正在调用工具…";
    }
  } else if (isActiveRunStatus(task.status)) {
    if (task.status === "waiting_for_approval") {
      actionText = "等待确认操作…";
    } else if (task.status === "waiting_for_input") {
      actionText = "等待补充信息…";
    } else if (task.status === "cancelling") {
      actionText = "正在停止任务…";
    } else if (task.status === "queued") {
      actionText = "排队等待执行…";
    } else if (hasReasoning || completedCount > 0) {
      actionText = "正在思考与整理…";
    } else {
      actionText = "正在启动任务…";
    }
  }

  const stepProgress =
    totalCount > 0 ? `已完成 ${completedCount}/${totalCount} 步` : null;

  if (actionText && stepProgress) {
    return `${actionText} · ${stepProgress}`;
  }
  return actionText ?? stepProgress;
}

function resolveTaskDurationLabel(
  task: SubagentTaskSummary,
  nowMs: number,
): string | null {
  if (!task.first_started_at) {
    return null;
  }
  const startMs = Date.parse(task.first_started_at);
  if (Number.isNaN(startMs)) {
    return null;
  }
  if (task.finished_at) {
    const endMs = Date.parse(task.finished_at);
    if (Number.isNaN(endMs)) {
      return null;
    }
    return formatDurationMs(Math.max(0, endMs - startMs));
  }
  if (isActiveRunStatus(task.status)) {
    return formatDurationMs(Math.max(0, nowMs - startMs));
  }
  return null;
}

function scrollElementIntoViewById(elementId: string) {
  if (typeof document === "undefined") {
    return;
  }
  const target = document.getElementById(elementId);
  target?.scrollIntoView({ behavior: "smooth", block: "center" });
}

function SubagentTaskCard({
  nowMs,
  onJumpToSubagentInput,
  onPreviewFile,
  sessionId,
  task,
}: {
  nowMs: number;
  onJumpToSubagentInput?: (subRunId: string) => void;
  onPreviewFile?: (target: FilePreviewTarget) => void;
  sessionId: string;
  task: SubagentTaskSummary;
}) {
  const [expanded, setExpanded] = useState(false);
  const [outputExpanded, setOutputExpanded] = useState(false);

  const detailQuery = useRunDetails(sessionId, task.sub_run_id, expanded);
  const toolCallsQuery = useRunToolCalls(sessionId, task.sub_run_id, expanded);
  const hasReasoning = Boolean(task.has_reasoning || detailQuery.data?.has_reasoning);

  const reasoningQuery = useInfiniteQuery<
    ApiSchemas["ReasoningPage"],
    Error,
    InfiniteData<ApiSchemas["ReasoningPage"]>,
    QueryKey,
    number
  >({
    enabled: Boolean(expanded && hasReasoning),
    getNextPageParam: (page) => page.next_after_round ?? undefined,
    initialPageParam: 0,
    queryFn: ({ pageParam }) =>
      listRunReasoning(sessionId, task.sub_run_id, pageParam),
    queryKey: chatKeys.reasoning(sessionId, task.sub_run_id),
  });

  const toolCalls = useMemo(() => {
    const flattened = (toolCallsQuery.data?.pages ?? []).flatMap(
      (page) => page.items,
    );
    return Array.from(
      new Map(flattened.map((item) => [item.ordinal, item])).values(),
    ).sort((left, right) => left.ordinal - right.ordinal);
  }, [toolCallsQuery.data?.pages]);

  const reasoningRounds = useMemo<ReasoningRound[]>(() => {
    const map = new Map<number, ReasoningRound>();
    for (const page of reasoningQuery.data?.pages ?? []) {
      for (const round of page.items) {
        map.set(round.round_no, round);
      }
    }
    return Array.from(map.values()).sort(
      (left, right) => left.round_no - right.round_no,
    );
  }, [reasoningQuery.data?.pages]);

  const inputInteractions = detailQuery.data?.input_interactions ?? [];
  const finalOutputText =
    task.status === "completed" || detailQuery.data?.status === "completed"
      ? detailQuery.data?.final_output_text?.trim() || null
      : null;

  const badge = subagentStatusBadge(task.status);
  const durationLabel = resolveTaskDurationLabel(task, nowMs);
  const actionLine = resolveTaskActionLine(task);

  const isRunningLike =
    task.status === "running" ||
    task.status === "queued" ||
    task.status === "cancelling";
  const isWaitingApproval = task.status === "waiting_for_approval";
  const isWaitingInput = task.status === "waiting_for_input";
  const isFailed = task.status === "failed";

  const cardSurfaceClass = isWaitingApproval
    ? "border-warning/60 bg-warning/5"
    : isWaitingInput
      ? "border-info/60 bg-info/5"
      : isFailed
        ? "border-danger/60 bg-danger/5"
        : "border-border-subtle bg-canvas";

  const hasLongOutput = Boolean(finalOutputText && finalOutputText.length > 360);

  return (
    <li className={cn("rounded-lg border transition-colors", cardSurfaceClass)}>
      <div className="flex flex-wrap items-start justify-between gap-2 px-3 py-2.5">
        <div className="min-w-0 flex-1 space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            {isRunningLike ? (
              <span
                aria-hidden="true"
                className="h-2 w-2 shrink-0 rounded-full bg-brand-hover animate-pulse motion-reduce:animate-none"
              />
            ) : task.status === "completed" ? (
              <CheckCircle2
                aria-hidden="true"
                className="h-3.5 w-3.5 shrink-0 text-success"
              />
            ) : isFailed ? (
              <AlertCircle
                aria-hidden="true"
                className="h-3.5 w-3.5 shrink-0 text-danger"
              />
            ) : task.status === "cancelled" ? (
              <XCircle
                aria-hidden="true"
                className="h-3.5 w-3.5 shrink-0 text-text-tertiary"
              />
            ) : (
              <span
                aria-hidden="true"
                className={cn(
                  "h-2 w-2 shrink-0 rounded-full",
                  isWaitingApproval ? "bg-warning" : "bg-info",
                )}
              />
            )}

            <span className="rounded bg-subtle px-1.5 py-0.5 text-[11px] font-medium text-text-tertiary tabular-nums">
              #{task.task_index}
            </span>
            <span className="text-xs font-semibold text-text-primary">
              {task.subagent_name}
            </span>
            <Badge variant={badge.variant}>{badge.label}</Badge>
            {durationLabel ? (
              <span className="text-[11px] text-text-tertiary tabular-nums">
                {durationLabel}
              </span>
            ) : null}
          </div>

          {task.task_summary ? (
            <p className="text-xs leading-relaxed text-text-secondary">
              {task.task_summary}
            </p>
          ) : null}

          {actionLine ? (
            <p className="truncate text-[11px] text-text-tertiary">
              {actionLine}
            </p>
          ) : null}

          {task.error_code ? (
            <p className="text-xs text-danger">
              {runFailureReason(task.error_code)}
            </p>
          ) : null}
        </div>

        <div className="flex shrink-0 items-center gap-1.5">
          {isWaitingApproval ? (
            <Button
              onClick={() =>
                scrollElementIntoViewById("subagent-approval-heading")
              }
              size="xs"
              variant="outline"
            >
              <span>前往确认</span>
              <ArrowUpRight aria-hidden="true" className="h-3 w-3" />
            </Button>
          ) : null}

          {isWaitingInput ? (
            <Button
              onClick={() => {
                onJumpToSubagentInput?.(task.sub_run_id);
                scrollElementIntoViewById("waiting-subagent-input-heading");
              }}
              size="xs"
              variant="outline"
            >
              <span>前往补充</span>
              <ArrowUpRight aria-hidden="true" className="h-3 w-3" />
            </Button>
          ) : null}

          <button
            aria-expanded={expanded}
            className="inline-flex shrink-0 items-center gap-1 rounded-md px-2 py-1 text-xs font-medium text-text-secondary transition-colors hover:bg-subtle hover:text-text-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring-focus"
            data-compact-control="true"
            onClick={() => setExpanded((value) => !value)}
            type="button"
          >
            <span>{expanded ? "收起详情" : "查看详情"}</span>
            <ChevronDown
              aria-hidden="true"
              className={cn(
                "h-3.5 w-3.5 transition-transform duration-150",
                expanded && "rotate-180",
              )}
            />
          </button>
        </div>
      </div>

      {expanded ? (
        <div className="space-y-3 border-t border-border-subtle bg-subtle/35 px-3.5 py-3 text-xs">
          {detailQuery.isPending || toolCallsQuery.isPending ? (
            <div className="space-y-2" role="status">
              <span className="sr-only">正在加载协作任务详情…</span>
              <Skeleton className="h-4 w-2/3" />
              <Skeleton className="h-4 w-1/2" />
            </div>
          ) : detailQuery.isError ? (
            <InlineAlert
              action={
                <Button
                  onClick={() => void detailQuery.refetch()}
                  size="xs"
                  variant="outline"
                >
                  重试
                </Button>
              }
              description="协作任务详情加载失败。"
              variant="danger"
            />
          ) : toolCallsQuery.isError ? (
            <InlineAlert
              action={
                <Button
                  onClick={() => void toolCallsQuery.refetch()}
                  size="xs"
                  variant="outline"
                >
                  重试
                </Button>
              }
              description="协作任务步骤加载失败。"
              variant="danger"
            />
          ) : (
            <>
              {(toolCalls.length > 0 ||
                reasoningRounds.length > 0 ||
                hasReasoning) && (
                <div className="space-y-1.5">
                  <h4 className="text-[11px] font-semibold text-text-secondary">
                    执行过程
                  </h4>
                  <InterleavedRunTimelineCore
                    hasNextReasoningPage={Boolean(reasoningQuery.hasNextPage)}
                    hasNextToolCallsPage={Boolean(toolCallsQuery.hasNextPage)}
                    isActive={isActiveRunStatus(task.status)}
                    isFetchingNextToolCallsPage={
                      toolCallsQuery.isFetchingNextPage
                    }
                    isFetchingReasoning={reasoningQuery.isFetching}
                    isReasoningError={reasoningQuery.isError}
                    isReasoningPending={hasReasoning && reasoningQuery.isPending}
                    isToolCallsError={toolCallsQuery.isError}
                    onFetchNextReasoningPage={() =>
                      void reasoningQuery.fetchNextPage()
                    }
                    onFetchNextToolCallsPage={() =>
                      void toolCallsQuery.fetchNextPage()
                    }
                    onPreviewFile={onPreviewFile}
                    onRefetchReasoning={() => void reasoningQuery.refetch()}
                    onRefetchToolCalls={() => void toolCallsQuery.refetch()}
                    reasoningRounds={reasoningRounds}
                    runId={task.sub_run_id}
                    sessionId={sessionId}
                    toolCalls={toolCalls}
                  />
                </div>
              )}

              {inputInteractions.length > 0 ? (
                <div className="space-y-2">
                  <h4 className="text-[11px] font-semibold text-text-secondary">
                    补充问答记录
                  </h4>
                  <ol className="space-y-2">
                    {inputInteractions.map((interaction) => (
                      <li
                        className="space-y-1.5 rounded-lg border border-border-subtle bg-canvas p-2.5"
                        key={interaction.input_request_id}
                      >
                        <div className="flex flex-wrap items-center justify-between gap-2">
                          <Badge
                            variant={
                              interaction.status === "answered"
                                ? "success"
                                : interaction.status === "pending"
                                  ? "info"
                                  : "neutral"
                            }
                          >
                            {interactionStatusLabel(interaction.status)}
                          </Badge>
                          <span className="text-[11px] text-text-tertiary">
                            {formatDateTime(interaction.created_at)}
                          </span>
                        </div>
                        <div>
                          <div className="text-[11px] font-medium text-text-tertiary">
                            提问
                          </div>
                          <MarkdownContent
                            className="text-xs"
                            text={interaction.question_text}
                          />
                        </div>
                        <div>
                          <div className="text-[11px] font-medium text-text-tertiary">
                            回答
                          </div>
                          {interaction.answer_text ? (
                            <MarkdownContent
                              className="text-xs"
                              text={interaction.answer_text}
                            />
                          ) : (
                            <p className="text-text-tertiary">
                              {interaction.status === "pending"
                                ? "等待补充回答…"
                                : "无回答内容"}
                            </p>
                          )}
                        </div>
                      </li>
                    ))}
                  </ol>
                </div>
              ) : null}

              {finalOutputText ? (
                <div className="space-y-1.5">
                  <div className="flex items-center justify-between gap-2">
                    <h4 className="text-[11px] font-semibold text-text-secondary">
                      执行结果摘要
                    </h4>
                    {hasLongOutput ? (
                      <button
                        className="text-[11px] font-medium text-brand hover:underline focus-visible:outline-2 focus-visible:outline-ring-focus"
                        onClick={() => setOutputExpanded((value) => !value)}
                        type="button"
                      >
                        {outputExpanded ? "收起" : "展开全文"}
                      </button>
                    ) : null}
                  </div>
                  <div className="relative overflow-hidden rounded-lg border border-border-subtle bg-canvas px-3 py-2.5">
                    <div
                      className={cn(
                        "text-xs leading-relaxed text-text-primary",
                        !outputExpanded && hasLongOutput && "max-h-48 overflow-hidden",
                      )}
                    >
                      <MarkdownContent className="text-xs" text={finalOutputText} />
                    </div>
                    {!outputExpanded && hasLongOutput ? (
                      <div
                        aria-hidden="true"
                        className="pointer-events-none absolute inset-x-0 bottom-0 h-10 bg-gradient-to-t from-canvas to-transparent"
                      />
                    ) : null}
                  </div>
                </div>
              ) : null}

              {toolCalls.length === 0 &&
              reasoningRounds.length === 0 &&
              !hasReasoning &&
              inputInteractions.length === 0 &&
              !finalOutputText ? (
                <p className="text-text-tertiary">
                  该协作任务暂无执行步骤或问答记录。
                </p>
              ) : null}
            </>
          )}
        </div>
      ) : null}
    </li>
  );
}

export interface SubagentTaskGroupProps {
  onJumpToSubagentInput?: (subRunId: string) => void;
  onPreviewFile?: (target: FilePreviewTarget) => void;
  sessionId: string;
  tasks: readonly SubagentTaskSummary[];
}

/**
 * 同轮次协作任务组：提供组级进度条、状态计数汇总、组级统一 1s 实时计时器与按需展开详情。
 */
export function SubagentTaskGroup({
  onJumpToSubagentInput,
  onPreviewFile,
  sessionId,
  tasks,
}: SubagentTaskGroupProps) {
  const hasTickingTask = useMemo(
    () =>
      tasks.some(
        (task) =>
          isActiveRunStatus(task.status) && Boolean(task.first_started_at),
      ),
    [tasks],
  );
  const [nowMs, setNowMs] = useState(() => Date.now());

  useEffect(() => {
    if (!hasTickingTask) {
      return;
    }
    setNowMs(Date.now());
    const timer = window.setInterval(() => {
      setNowMs(Date.now());
    }, 1_000);
    return () => {
      window.clearInterval(timer);
    };
  }, [hasTickingTask]);

  if (tasks.length === 0) {
    return null;
  }

  let completedCount = 0;
  let runningCount = 0;
  let waitingApprovalCount = 0;
  let waitingInputCount = 0;
  let failedCount = 0;

  for (const task of tasks) {
    if (task.status === "completed") {
      completedCount++;
    } else if (task.status === "failed") {
      failedCount++;
    } else if (task.status === "waiting_for_approval") {
      waitingApprovalCount++;
    } else if (task.status === "waiting_for_input") {
      waitingInputCount++;
    } else if (isActiveRunStatus(task.status)) {
      runningCount++;
    }
  }

  const totalCount = tasks.length;
  const progressPercent = Math.round((completedCount / totalCount) * 100);
  const barColorClass =
    failedCount > 0
      ? "bg-danger"
      : runningCount > 0
        ? "bg-brand-hover animate-pulse motion-reduce:animate-none"
        : completedCount === totalCount
          ? "bg-success"
          : "bg-brand";

  return (
    <div className="space-y-2 rounded-xl border border-border-subtle bg-subtle/40 p-2.5">
      <div className="space-y-1.5">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-1.5 text-[11px] font-semibold text-text-secondary">
            <Layers aria-hidden="true" className="h-3.5 w-3.5" />
            <span>协作任务</span>
            <span className="font-normal text-text-tertiary tabular-nums">
              {completedCount}/{totalCount} 已完成
            </span>
          </div>
          <div className="flex flex-wrap items-center gap-1.5">
            {runningCount > 0 ? (
              <Badge variant="brand">{runningCount} 运行中</Badge>
            ) : null}
            {waitingApprovalCount > 0 ? (
              <Badge variant="warning">{waitingApprovalCount} 待确认</Badge>
            ) : null}
            {waitingInputCount > 0 ? (
              <Badge variant="info">{waitingInputCount} 待补充</Badge>
            ) : null}
            {failedCount > 0 ? (
              <Badge variant="danger">{failedCount} 失败</Badge>
            ) : null}
          </div>
        </div>

        <div
          aria-label={`协作任务进度 ${completedCount}/${totalCount}`}
          aria-valuemax={totalCount}
          aria-valuemin={0}
          aria-valuenow={completedCount}
          className="h-1 w-full overflow-hidden rounded-full bg-border-subtle"
          role="progressbar"
        >
          <div
            className={cn(
              "h-full rounded-full transition-all duration-300",
              barColorClass,
            )}
            style={{ width: `${progressPercent}%` }}
          />
        </div>
      </div>

      <ul aria-label="协作任务列表" className="space-y-2">
        {tasks.map((task) => (
          <SubagentTaskCard
            key={task.sub_run_id}
            nowMs={nowMs}
            onJumpToSubagentInput={onJumpToSubagentInput}
            onPreviewFile={onPreviewFile}
            sessionId={sessionId}
            task={task}
          />
        ))}
      </ul>
    </div>
  );
}
