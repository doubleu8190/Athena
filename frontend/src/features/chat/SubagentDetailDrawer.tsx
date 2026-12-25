import {
  useInfiniteQuery,
  useQueryClient,
  type InfiniteData,
  type QueryKey,
} from "@tanstack/react-query";
import {
  AlertCircle,
  ArrowUpRight,
  CheckCircle2,
  Layers,
  XCircle,
} from "lucide-react";
import { memo, useCallback, useEffect, useMemo, useState } from "react";

import type { ApiSchemas } from "../../shared/api/client";
import { formatDateTime } from "../../shared/lib/format";
import {
  Badge,
  Button,
  InlineAlert,
  Sheet,
  SheetBody,
  SheetContent,
  SheetDescription,
  SheetHeader,
  SheetTitle,
  Skeleton,
  cn,
} from "../../shared/ui";
import { MarkdownContent } from "../../shared/ui/MarkdownContent";
import type { FilePreviewTarget } from "../files/model";
import { listRunReasoning } from "./api";
import { runFailureReason } from "./FailedRunCard";
import { useRunDetails, useRunToolCalls } from "./hooks";
import { InterleavedRunTimelineCore } from "./InterleavedRunTimelineCore";
import {
  isActiveRunStatus,
  isTerminalRunStatus,
  type ReasoningRound,
  type RunStatus,
  type SubagentTaskSummary,
} from "./model";
import { chatKeys } from "./queryKeys";
import { projectRunStatus } from "./runStream";
import {
  resolveTaskDurationLabel,
  scrollElementIntoViewById,
  subagentStatusBadge,
} from "./SubagentTaskGroup";
import { useRunStream } from "./useRunStream";
import { patchCachedRunProjection } from "./useSessionChatCommands";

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

export interface SubagentDetailDrawerProps {
  onJumpToSubagentInput?: (subRunId: string) => void;
  onOpenChange: (open: boolean) => void;
  onPreviewFile?: (target: FilePreviewTarget) => void;
  onSelectSubRun: (subRunId: string) => void;
  open: boolean;
  parentRunId?: string | null;
  selectedSubRunId: string | null;
  sessionId: string;
  tasks: readonly SubagentTaskSummary[];
}

/**
 * 右侧协作任务详情抽屉（Radix Sheet）：
 * - 集中展示单个子任务的思考过程、工具步骤、补充问答记录与执行结果；
 * - 顶部提供同父 Run 下多子任务快速切换栏；
 * - 仅在抽屉打开且选中子任务处于活跃态时建立单条按需 SSE，实时渲染流式思考与流式输出，
 *   切换任务或关闭抽屉即刻断开，严守浏览器并发连接数上限。
 */
export const SubagentDetailDrawer = memo(function SubagentDetailDrawer({
  onJumpToSubagentInput,
  onOpenChange,
  onPreviewFile,
  onSelectSubRun,
  open,
  parentRunId = null,
  selectedSubRunId,
  sessionId,
  tasks,
}: SubagentDetailDrawerProps) {
  const queryClient = useQueryClient();

  const selectedTask = useMemo(
    () => tasks.find((task) => task.sub_run_id === selectedSubRunId) ?? null,
    [selectedSubRunId, tasks],
  );

  const queryEnabled = open && Boolean(selectedSubRunId);
  const detailQuery = useRunDetails(sessionId, selectedSubRunId, queryEnabled);
  const toolCallsQuery = useRunToolCalls(
    sessionId,
    selectedSubRunId,
    queryEnabled,
  );

  const baseStatus: RunStatus | null =
    detailQuery.data?.status ?? selectedTask?.status ?? null;
  const shouldStream =
    open && Boolean(selectedSubRunId) && isActiveRunStatus(baseStatus);

  const handleStreamReconcile = useCallback(() => {
    if (!selectedSubRunId) {
      return;
    }
    void queryClient.invalidateQueries({
      queryKey: chatKeys.run(sessionId, selectedSubRunId),
    });
    void queryClient.invalidateQueries({
      queryKey: chatKeys.toolCalls(sessionId, selectedSubRunId),
    });
    void queryClient.invalidateQueries({
      queryKey: chatKeys.reasoning(sessionId, selectedSubRunId),
    });
  }, [queryClient, selectedSubRunId, sessionId]);

  const handleStreamReasoningChanged = useCallback(
    (runId: string) => {
      void queryClient.invalidateQueries({
        queryKey: chatKeys.reasoning(sessionId, runId),
      });
    },
    [queryClient, sessionId],
  );

  const subStream = useRunStream({
    onReasoningChanged: handleStreamReasoningChanged,
    onReconcile: handleStreamReconcile,
    runId: shouldStream ? selectedSubRunId : null,
    sessionId,
    status: shouldStream ? baseStatus : null,
  });

  const effectiveStatus: RunStatus | null = projectRunStatus({
    queryStatus: baseStatus,
    runId: selectedSubRunId,
    streamRunId: subStream.state.runId,
    streamStatus: subStream.state.status,
  });

  const isActive = isActiveRunStatus(effectiveStatus);
  const isTerminal = isTerminalRunStatus(effectiveStatus);

  // 仅当抽屉打开且选中子任务活跃且已开始计时时维护 1s 计时器。
  const firstStartedAt =
    detailQuery.data?.first_started_at ?? selectedTask?.first_started_at ?? null;
  const finishedAt =
    detailQuery.data?.finished_at ?? selectedTask?.finished_at ?? null;
  const shouldTick = open && isActive && Boolean(firstStartedAt) && !finishedAt;
  const [nowMs, setNowMs] = useState(() => Date.now());

  useEffect(() => {
    if (!shouldTick) {
      return;
    }
    setNowMs(Date.now());
    const timer = window.setInterval(() => {
      setNowMs(Date.now());
    }, 1_000);
    return () => {
      window.clearInterval(timer);
    };
  }, [shouldTick]);

  // 子任务通过 SSE 进入终态时，主动触发一次详情、工具列表与父 Run 缓存刷新以确保落库数据一致。
  useEffect(() => {
    if (!open || !selectedSubRunId || !isTerminal) {
      return;
    }
    if (subStream.state.runId === selectedSubRunId && subStream.state.hasSnapshot) {
      void queryClient.invalidateQueries({
        queryKey: chatKeys.run(sessionId, selectedSubRunId),
      });
      void queryClient.invalidateQueries({
        queryKey: chatKeys.toolCalls(sessionId, selectedSubRunId),
      });
      void queryClient.invalidateQueries({
        queryKey: chatKeys.reasoning(sessionId, selectedSubRunId),
      });
      if (parentRunId) {
        void queryClient.invalidateQueries({
          queryKey: chatKeys.run(sessionId, parentRunId),
        });
        void queryClient.invalidateQueries({
          queryKey: chatKeys.latestRun(sessionId),
        });
      }
    }
  }, [
    isTerminal,
    open,
    parentRunId,
    queryClient,
    selectedSubRunId,
    sessionId,
    subStream.state.hasSnapshot,
    subStream.state.runId,
  ]);

  // 抽屉拉取到子 Run 最新权威详情且状态/结束时间领先于父 Run 投影时（如父 Run 已 cancelled 关闭 SSE，
  // 而子 Run 随后从 cancelling 收敛至 cancelled），立即同步回写父 Run 缓存并触发父投影刷新，消除左右状态割裂。
  useEffect(() => {
    const detail = detailQuery.data;
    if (!open || !parentRunId || !detail || !selectedTask) {
      return;
    }
    if (detail.id !== selectedTask.sub_run_id) {
      return;
    }
    if (
      detail.status === selectedTask.status &&
      !isTerminalRunStatus(detail.status)
    ) {
      return;
    }
    const nextFinishedAt = detail.finished_at ?? selectedTask.finished_at ?? null;
    const prevFinishedAt = selectedTask.finished_at ?? null;
    const nextStartedAt =
      detail.first_started_at ?? selectedTask.first_started_at ?? null;
    const prevStartedAt = selectedTask.first_started_at ?? null;
    const nextErrorCode = detail.error_code ?? selectedTask.error_code ?? null;
    const prevErrorCode = selectedTask.error_code ?? null;
    if (
      detail.status === selectedTask.status &&
      nextFinishedAt === prevFinishedAt &&
      nextStartedAt === prevStartedAt &&
      nextErrorCode === prevErrorCode
    ) {
      return;
    }
    patchCachedRunProjection(queryClient, sessionId, parentRunId, (existing) => {
      if (!existing.subagent_tasks?.length) {
        return existing;
      }
      return {
        ...existing,
        subagent_tasks: existing.subagent_tasks.map((task) =>
          task.sub_run_id === detail.id
            ? {
                ...task,
                error_code: nextErrorCode,
                finished_at: nextFinishedAt,
                first_started_at: nextStartedAt,
                status: detail.status,
              }
            : task,
        ),
      };
    });
    void queryClient.invalidateQueries({
      queryKey: chatKeys.run(sessionId, parentRunId),
    });
    void queryClient.invalidateQueries({
      queryKey: chatKeys.latestRun(sessionId),
    });
  }, [detailQuery.data, open, parentRunId, queryClient, selectedTask, sessionId]);

  const hasPersistedReasoning = Boolean(
    selectedTask?.has_reasoning ||
      detailQuery.data?.has_reasoning ||
      subStream.state.savedReasoningRounds.length > 0,
  );
  const reasoningQuery = useInfiniteQuery<
    ApiSchemas["ReasoningPage"],
    Error,
    InfiniteData<ApiSchemas["ReasoningPage"]>,
    QueryKey,
    number
  >({
    enabled: Boolean(
      open && selectedSubRunId && hasPersistedReasoning,
    ),
    getNextPageParam: (page) => page.next_after_round ?? undefined,
    initialPageParam: 0,
    queryFn: ({ pageParam }) =>
      listRunReasoning(sessionId, selectedSubRunId ?? "", pageParam),
    queryKey: chatKeys.reasoning(sessionId, selectedSubRunId ?? ""),
  });

  const toolCalls = useMemo(() => {
    const flattened = (toolCallsQuery.data?.pages ?? []).flatMap(
      (page) => page.items,
    );
    return Array.from(
      new Map(flattened.map((item) => [item.ordinal, item])).values(),
    ).sort((left, right) => left.ordinal - right.ordinal);
  }, [toolCallsQuery.data?.pages]);

  const mergedReasoningRounds = useMemo<ReasoningRound[]>(() => {
    const map = new Map<number, ReasoningRound>();
    if (isActive && subStream.state.runId === selectedSubRunId) {
      for (const round of subStream.reasoning) {
        map.set(round.round_no, round);
      }
    }
    for (const page of reasoningQuery.data?.pages ?? []) {
      for (const round of page.items) {
        map.set(round.round_no, round);
      }
    }
    return Array.from(map.values()).sort(
      (left, right) => left.round_no - right.round_no,
    );
  }, [
    isActive,
    reasoningQuery.data?.pages,
    selectedSubRunId,
    subStream.reasoning,
    subStream.state.runId,
  ]);

  const inputInteractions = detailQuery.data?.input_interactions ?? [];
  const finalOutputText =
    effectiveStatus === "completed"
      ? detailQuery.data?.final_output_text?.trim() ||
        (subStream.state.runId === selectedSubRunId
          ? subStream.state.finalOutputText?.trim() || null
          : null)
      : null;
  const liveOutputText =
    !finalOutputText &&
    subStream.state.runId === selectedSubRunId &&
    subStream.state.transientText.trim().length > 0
      ? subStream.state.transientText
      : null;

  const badge = effectiveStatus ? subagentStatusBadge(effectiveStatus) : null;
  const durationLabel = selectedTask
    ? resolveTaskDurationLabel(
        {
          ...selectedTask,
          finished_at: finishedAt,
          first_started_at: firstStartedAt,
          status: effectiveStatus ?? selectedTask.status,
        },
        nowMs,
      )
    : null;
  const errorCode =
    detailQuery.data?.error_code ?? selectedTask?.error_code ?? null;
  const titleName =
    selectedTask?.subagent_name ??
    detailQuery.data?.subagent_name ??
    "协作任务详情";

  const selectedPendingInteractions =
    detailQuery.data?.pending_interactions ??
    selectedTask?.pending_interactions ??
    [];
  const selectedHasApproval = selectedPendingInteractions.some(
    (item) => item.type === "tool_approval",
  );
  const selectedHasInput = selectedPendingInteractions.some(
    (item) => item.type === "user_input",
  );
  const selectedIsPureInput = !selectedHasApproval && selectedHasInput;

  const handleJumpUserAction = () => {
    if (!selectedSubRunId) {
      return;
    }
    onJumpToSubagentInput?.(selectedSubRunId);
    onOpenChange(false);
    window.setTimeout(() => {
      scrollElementIntoViewById("interaction-dock-card");
    }, 60);
  };

    return (
      <Sheet onOpenChange={onOpenChange} open={open}>
      <SheetContent
        className="w-full sm:max-w-xl"
        side="right"
      >
        <SheetHeader>
          <SheetTitle className="flex flex-wrap items-center gap-2 pr-6">
            <span className="sr-only">协作任务详情：</span>
            <Layers
              aria-hidden="true"
              className="h-4 w-4 shrink-0 text-text-secondary"
            />
            {selectedTask ? (
              <span className="rounded bg-subtle px-1.5 py-0.5 text-xs font-medium text-text-tertiary tabular-nums">
                #{selectedTask.task_index}
              </span>
            ) : null}
            <span className="truncate">{titleName}</span>
            {badge ? <Badge variant={badge.variant}>{badge.label}</Badge> : null}
            {durationLabel ? (
              <span className="text-xs font-normal text-text-tertiary tabular-nums">
                {durationLabel}
              </span>
            ) : null}
          </SheetTitle>
          <SheetDescription>
            {selectedTask?.task_summary ||
              "实时查看协作子任务的思考过程、工具步骤与执行结果。"}
          </SheetDescription>

          {tasks.length > 1 ? (
            <div
              aria-label="切换协作任务"
              className="flex flex-wrap items-center gap-1.5 pt-2"
              role="group"
            >
              {tasks.map((task) => {
                const isSelected = task.sub_run_id === selectedSubRunId;
                const dotClass =
                  task.status === "completed"
                    ? "bg-success"
                    : task.status === "failed"
                      ? "bg-danger"
                      : task.status === "waiting_for_user_action"
                        ? "bg-warning"
                        : isActiveRunStatus(task.status)
                          ? "bg-brand-hover animate-pulse motion-reduce:animate-none"
                          : "bg-text-tertiary";
                return (
                  <button
                    aria-pressed={isSelected}
                    className={cn(
                      "inline-flex items-center gap-1.5 rounded-full border px-2.5 py-1 text-xs font-medium transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring-focus",
                      isSelected
                        ? "border-brand bg-brand-subtle text-brand"
                        : "border-border-subtle bg-canvas text-text-secondary hover:border-border-default hover:text-text-primary",
                    )}
                    data-compact-control="true"
                    key={task.sub_run_id}
                    onClick={() => onSelectSubRun(task.sub_run_id)}
                    type="button"
                  >
                    <span
                      aria-hidden="true"
                      className={cn("h-1.5 w-1.5 shrink-0 rounded-full", dotClass)}
                    />
                    <span className="tabular-nums">#{task.task_index}</span>
                    <span className="max-w-[120px] truncate">
                      {task.subagent_name}
                    </span>
                  </button>
                );
              })}
            </div>
          ) : null}
        </SheetHeader>

        <SheetBody className="space-y-4 text-xs">
          {effectiveStatus === "waiting_for_user_action" ? (
            <InlineAlert
              action={
                <Button
                  onClick={handleJumpUserAction}
                  size="xs"
                  variant="outline"
                >
                  <span>{selectedIsPureInput ? "前往补充" : "前往处理"}</span>
                  <ArrowUpRight aria-hidden="true" className="h-3 w-3" />
                </Button>
              }
              description={
                selectedHasApproval && selectedHasInput
                  ? "该协作任务正在等待您确认工具操作并补充信息。"
                  : selectedHasApproval
                    ? "该协作任务正在等待您确认敏感工具操作。"
                    : "该协作任务需要您补充信息后才能继续执行。"
              }
              variant={selectedIsPureInput ? "info" : "warning"}
            />
          ) : null}

          {effectiveStatus === "failed" && errorCode ? (
            <InlineAlert
              description={runFailureReason(errorCode)}
              title="执行失败"
              variant="danger"
            />
          ) : null}

          {subStream.state.notice && isActive ? (
            <InlineAlert description={subStream.state.notice} variant="warning" />
          ) : null}

          {!selectedSubRunId ? null : detailQuery.isPending &&
            toolCallsQuery.isPending &&
            mergedReasoningRounds.length === 0 &&
            !liveOutputText ? (
            <div className="space-y-2.5" role="status">
              <span className="sr-only">正在加载协作任务详情…</span>
              <Skeleton className="h-5 w-2/3" />
              <Skeleton className="h-16 w-full rounded-lg" />
              <Skeleton className="h-12 w-full rounded-lg" />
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
                mergedReasoningRounds.length > 0 ||
                hasPersistedReasoning) && (
                <section aria-label="执行过程" className="space-y-2">
                  <h3 className="text-xs font-semibold text-text-secondary">
                    执行过程
                  </h3>
                  <InterleavedRunTimelineCore
                    hasNextReasoningPage={Boolean(reasoningQuery.hasNextPage)}
                    hasNextToolCallsPage={Boolean(toolCallsQuery.hasNextPage)}
                    isActive={isActive}
                    isFetchingNextToolCallsPage={
                      toolCallsQuery.isFetchingNextPage
                    }
                    isFetchingReasoning={reasoningQuery.isFetching}
                    isReasoningError={reasoningQuery.isError}
                    isReasoningPending={
                      hasPersistedReasoning &&
                      reasoningQuery.isPending &&
                      mergedReasoningRounds.length === 0
                    }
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
                    reasoningRounds={mergedReasoningRounds}
                    runId={selectedSubRunId}
                    sessionId={sessionId}
                    toolCalls={toolCalls}
                  />
                </section>
              )}

              {inputInteractions.length > 0 ? (
                <section aria-label="补充问答记录" className="space-y-2">
                  <h3 className="text-xs font-semibold text-text-secondary">
                    补充问答记录
                  </h3>
                  <ol className="space-y-2">
                    {inputInteractions.map((interaction) => (
                      <li
                        className="space-y-1.5 rounded-lg border border-border-subtle bg-canvas p-3"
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
                </section>
              ) : null}

              {liveOutputText ? (
                <section aria-label="实时输出" className="space-y-2">
                  <div className="flex items-center gap-2">
                    <span
                      aria-hidden="true"
                      className="h-2 w-2 rounded-full bg-brand-hover animate-pulse motion-reduce:animate-none"
                    />
                    <h3 className="text-xs font-semibold text-text-secondary">
                      正在输出
                    </h3>
                  </div>
                  <div className="rounded-lg border border-brand-border/60 bg-canvas px-3.5 py-3 text-xs leading-relaxed text-text-primary">
                    <MarkdownContent className="text-xs" text={liveOutputText} />
                  </div>
                </section>
              ) : null}

              {finalOutputText ? (
                <section aria-label="执行结果摘要" className="space-y-2">
                  <div className="flex items-center gap-1.5">
                    <CheckCircle2
                      aria-hidden="true"
                      className="h-3.5 w-3.5 text-success"
                    />
                    <h3 className="text-xs font-semibold text-text-secondary">
                      执行结果摘要
                    </h3>
                  </div>
                  <div className="rounded-lg border border-border-subtle bg-canvas px-3.5 py-3 text-xs leading-relaxed text-text-primary">
                    <MarkdownContent
                      className="text-xs"
                      text={finalOutputText}
                    />
                  </div>
                </section>
              ) : null}

              {toolCalls.length === 0 &&
              mergedReasoningRounds.length === 0 &&
              !hasPersistedReasoning &&
              inputInteractions.length === 0 &&
              !liveOutputText &&
              !finalOutputText ? (
                <div className="flex items-center gap-2 rounded-lg border border-border-subtle bg-subtle/40 px-3.5 py-3 text-text-tertiary">
                  {effectiveStatus === "failed" ? (
                    <AlertCircle aria-hidden="true" className="h-4 w-4 text-danger" />
                  ) : effectiveStatus === "cancelled" ? (
                    <XCircle aria-hidden="true" className="h-4 w-4" />
                  ) : null}
                  <span>
                    {isActive
                      ? "子任务正在执行中，思考与步骤将实时同步显示…"
                      : "该协作任务暂无执行步骤或问答记录。"}
                  </span>
                </div>
              ) : null}
            </>
          )}
        </SheetBody>
      </SheetContent>
    </Sheet>
  );
});
