import {
  AlertCircle,
  ArrowUpRight,
  CheckCircle2,
  ChevronRight,
  Layers,
  XCircle,
} from "lucide-react";
import { useEffect, useMemo, useState } from "react";

import { Badge, Button, cn } from "../../shared/ui";
import { runFailureReason } from "./FailedRunCard";
import {
  isActiveRunStatus,
  type RunStatus,
  type SubagentTaskSummary,
} from "./model";
import { formatDurationMs } from "./ToolStepRow";

export function subagentStatusBadge(status: RunStatus): {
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

export function resolveTaskDurationLabel(
  task: Pick<
    SubagentTaskSummary,
    "finished_at" | "first_started_at" | "status"
  >,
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

export function scrollElementIntoViewById(elementId: string) {
  if (typeof document === "undefined") {
    return;
  }
  const target = document.getElementById(elementId);
  target?.scrollIntoView({ behavior: "smooth", block: "center" });
}

function SubagentTaskCard({
  isSelected,
  nowMs,
  onJumpToSubagentInput,
  onSelectSubagentTask,
  task,
}: {
  isSelected: boolean;
  nowMs: number;
  onJumpToSubagentInput?: (subRunId: string) => void;
  onSelectSubagentTask?: (subRunId: string) => void;
  task: SubagentTaskSummary;
}) {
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

  const cardSurfaceClass = isSelected
    ? "border-brand bg-brand-subtle/40"
    : isWaitingApproval
      ? "border-warning/60 bg-warning/5"
      : isWaitingInput
        ? "border-info/60 bg-info/5"
        : isFailed
          ? "border-danger/60 bg-danger/5"
          : "border-border-subtle bg-canvas";

  return (
    <li className={cn("rounded-lg border transition-colors", cardSurfaceClass)}>
      <div className="flex flex-wrap items-start justify-between gap-2 px-3 py-2.5">
        <div className="min-w-0 flex-1 space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            {isRunningLike ? (
              <span
                aria-hidden="true"
                className={cn(
                  "h-2 w-2 shrink-0 rounded-full animate-pulse motion-reduce:animate-none",
                  task.status === "cancelling" ? "bg-warning" : "bg-brand-hover",
                )}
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
            aria-pressed={isSelected}
            className="inline-flex shrink-0 items-center gap-1 rounded-md px-2 py-1 text-xs font-medium text-text-secondary transition-colors hover:bg-subtle hover:text-text-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring-focus"
            data-compact-control="true"
            onClick={() => onSelectSubagentTask?.(task.sub_run_id)}
            type="button"
          >
            <span>{isSelected ? "查看中" : "查看详情"}</span>
            <ChevronRight aria-hidden="true" className="h-3.5 w-3.5" />
          </button>
        </div>
      </div>
    </li>
  );
}

export interface SubagentTaskGroupProps {
  onJumpToSubagentInput?: (subRunId: string) => void;
  onSelectSubagentTask?: (subRunId: string) => void;
  selectedSubRunId?: string | null;
  tasks: readonly SubagentTaskSummary[];
}

/**
 * 同轮次协作任务组：提供组级进度条、状态计数汇总、组级统一 1s 实时计时器与侧边栏详情入口。
 */
export function SubagentTaskGroup({
  onJumpToSubagentInput,
  onSelectSubagentTask,
  selectedSubRunId = null,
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
  let cancellingCount = 0;
  let waitingApprovalCount = 0;
  let waitingInputCount = 0;
  let failedCount = 0;

  for (const task of tasks) {
    if (task.status === "completed") {
      completedCount++;
    } else if (task.status === "failed") {
      failedCount++;
    } else if (task.status === "cancelling") {
      cancellingCount++;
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
      : cancellingCount > 0
        ? "bg-warning animate-pulse motion-reduce:animate-none"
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
            {cancellingCount > 0 ? (
              <Badge variant="warning">{cancellingCount} 停止中</Badge>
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
            isSelected={selectedSubRunId === task.sub_run_id}
            key={task.sub_run_id}
            nowMs={nowMs}
            onJumpToSubagentInput={onJumpToSubagentInput}
            onSelectSubagentTask={onSelectSubagentTask}
            task={task}
          />
        ))}
      </ul>
    </div>
  );
}
