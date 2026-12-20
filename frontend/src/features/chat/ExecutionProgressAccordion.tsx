import { useInfiniteQuery, type InfiniteData, type QueryKey } from "@tanstack/react-query";
import {
  AlertCircle,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  Eye,
  Layers,
  Loader2,
  RefreshCw,
  Wrench,
  XCircle,
} from "lucide-react";
import { memo, useEffect, useMemo, useRef, useState } from "react";

import type { ApiSchemas } from "../../shared/api/client";
import { formatBytes, formatDateTime } from "../../shared/lib/format";
import {
  Badge,
  Button,
  Collapsible,
  CollapsibleContent,
  CollapsibleTrigger,
  InlineAlert,
  Skeleton,
  cn,
} from "../../shared/ui";
import { MarkdownContent } from "../../shared/ui/MarkdownContent";
import {
  canInlinePreviewFile,
  fileDisplayName,
  type FilePreviewTarget,
} from "../files/model";
import { SessionFileDownloadButton } from "../files/SessionFileDownloadButton";
import { listRunReasoning } from "./api";
import { runFailureReason } from "./FailedRunCard";
import { useRunDetails, useRunToolCalls, useToolCallDetail } from "./hooks";
import { InterleavedRunTimeline } from "./InterleavedRunTimeline";
import {
  extractContextCompressionProgress,
  isActiveRunStatus,
  isSkillTool,
  isTerminalRunStatus,
  resolveToolDisplayName,
  type FormattedToolArgument,
  type ReasoningRound,
  type Run,
  type RunEvent,
  type RunStatus,
  type RunToolCallSummary,
  type SubagentTaskSummary,
  type ToolOutcomeStatus,
} from "./model";
import { chatKeys } from "./queryKeys";
import type { ReasoningDisclosure } from "./ReasoningAccordion";
import { SafeSandboxCodePreview } from "./SafeSandboxCodePreview";
import { SafeSkillProjection } from "./SafeSkillProjection";

function formatDurationMs(durationMs: number | null): string | null {
  if (durationMs === null || durationMs < 0 || Number.isNaN(durationMs)) {
    return null;
  }
  if (durationMs < 1_000) {
    return `${Math.round(durationMs)} ms`;
  }
  return `${(durationMs / 1_000).toFixed(1)}s`;
}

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

function isTerminalToolStatus(status: string): boolean {
  return (
    status === "completed" ||
    status === "succeeded" ||
    status === "success" ||
    status === "ok" ||
    status === "failed" ||
    status === "error" ||
    status === "rejected" ||
    status === "denied" ||
    status === "cancelled" ||
    status === "unknown"
  );
}

function toolStatusBadge(status: string): {
  label: string;
  variant: "brand" | "danger" | "neutral" | "success" | "warning";
} {
  switch (status) {
    case "completed":
    case "succeeded":
    case "success":
    case "ok":
      return { label: "已完成", variant: "success" };
    case "rejected":
    case "denied":
      return { label: "已拒绝", variant: "warning" };
    case "waiting_for_approval":
    case "pending_approval":
      return { label: "待确认", variant: "warning" };
    case "failed":
    case "error":
    case "unknown":
      return { label: "执行失败", variant: "danger" };
    case "cancelled":
      return { label: "已取消", variant: "neutral" };
    default:
      return { label: "进行中", variant: "brand" };
  }
}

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

function outcomeStatusBadge(status: ToolOutcomeStatus): {
  label: string;
  variant: "danger" | "neutral" | "success" | "warning";
} {
  switch (status) {
    case "ok":
      return { label: "执行成功", variant: "success" };
    case "error":
      return { label: "执行失败", variant: "danger" };
    case "cancelled":
      return { label: "已取消", variant: "neutral" };
    case "unknown":
      return { label: "结果未知", variant: "warning" };
  }
}

/** 渲染后端白名单格式化后的结构化键值项（入参与出参共用）。 */
function FormattedKeyValueGrid({ items }: { items: FormattedToolArgument[] }) {
  return (
    <dl className="grid grid-cols-1 gap-x-5 gap-y-1.5 rounded-lg border border-border-subtle bg-canvas p-2.5 sm:grid-cols-2">
      {items.map((item) => (
        <div
          className="grid min-w-0 grid-cols-[minmax(68px,auto)_1fr] items-baseline gap-2"
          key={item.key}
        >
          <dt className="text-text-secondary">{item.label}</dt>
          <dd className="min-w-0 break-words font-medium text-text-primary">
            {item.value}
          </dd>
        </div>
      ))}
    </dl>
  );
}

function StepArtifactList({
  artifacts,
  onPreviewFile,
  sessionId,
}: {
  artifacts: NonNullable<
    ReturnType<typeof useToolCallDetail>["data"]
  >["artifacts"];
  onPreviewFile?: (target: FilePreviewTarget) => void;
  sessionId: string;
}) {
  if (!artifacts || artifacts.length === 0) {
    return null;
  }
  return (
    <div className="space-y-1.5 border-t border-border-subtle pt-2.5">
      <div className="text-[11px] font-semibold text-text-secondary">
        交付文件
      </div>
      <ul className="space-y-1.5">
        {artifacts.map((artifact) => {
          const displayName = fileDisplayName(artifact);
          const canPreview = Boolean(
            onPreviewFile &&
              canInlinePreviewFile(artifact.filename, artifact.mime_type),
          );
          return (
            <li
              className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-border-subtle bg-subtle/60 px-2.5 py-1.5"
              key={artifact.file_id}
            >
              <span className="min-w-0 flex-1">
                <strong className="block truncate text-xs font-medium text-text-primary">
                  {displayName}
                </strong>
                <small className="block truncate text-[11px] text-text-tertiary">
                  {artifact.filename} · {formatBytes(artifact.size_bytes)}
                </small>
              </span>
              <div className="flex shrink-0 flex-wrap items-center gap-2">
                {canPreview && onPreviewFile ? (
                  <button
                    aria-label={`预览文件：${displayName}`}
                    className="inline-flex items-center gap-1 rounded-md border border-border-default bg-canvas px-2 py-0.5 text-xs font-medium text-text-primary transition-colors hover:border-brand-border hover:bg-brand-subtle hover:text-brand focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring-focus"
                    data-compact-control="true"
                    onClick={() =>
                      onPreviewFile({
                        fileId: artifact.file_id,
                        filename: artifact.filename,
                        label: artifact.label,
                        mimeType: artifact.mime_type,
                        sizeBytes: artifact.size_bytes,
                      })
                    }
                    type="button"
                  >
                    <Eye aria-hidden="true" className="h-3 w-3" />
                    <span>预览</span>
                  </button>
                ) : null}
                <SessionFileDownloadButton
                  compact
                  fileId={artifact.file_id}
                  filename={displayName}
                  sessionId={sessionId}
                />
              </div>
            </li>
          );
        })}
      </ul>
    </div>
  );
}

/** 单个工具步骤行：点击展开后才按需懒加载 useToolCallDetail，并坚守技能安全投影铁律。 */
export function ToolStepRow({
  approvalDisplayName,
  call,
  onPreviewFile,
  runId,
  sessionId,
}: {
  approvalDisplayName?: string | null;
  call: RunToolCallSummary;
  onPreviewFile?: (target: FilePreviewTarget) => void;
  runId: string;
  sessionId: string;
}) {
  const [expanded, setExpanded] = useState(false);
  const details = useToolCallDetail(sessionId, runId, call.id, expanded);

  // 安全铁律：凡属技能工具（按 tool_id / function_name 或后端返回 safe_skill_projection 任一命中的），
  // 严格只渲染 SafeSkillProjection；缺失安全投影时展示安全阻断提示，绝不回退展示原始 arguments 或 outcome。
  const skillCall =
    isSkillTool(call.function_name, call.tool_id) ||
    Boolean(details.data?.safe_skill_projection);
  const skillProjection = details.data?.safe_skill_projection ?? null;
  const artifacts = details.data?.artifacts ?? [];
  const displayName = resolveToolDisplayName(call, approvalDisplayName);
  const statusInfo = toolStatusBadge(call.status);
  const durationLabel = formatDurationMs(call.duration_ms);
  const businessSummary = details.data?.business_summary?.trim() || null;
  const formattedArguments = details.data?.formatted_arguments ?? [];
  const hiddenArgumentCount = details.data?.hidden_argument_count ?? 0;
  const outcome = details.data?.outcome ?? null;
  const outcomeStatusInfo = outcome
    ? outcomeStatusBadge(outcome.status)
    : null;
  const outcomeSummary = outcome?.summary.trim() || null;
  const formattedResults = outcome?.formatted_results ?? [];
  const hiddenResultCount = outcome?.hidden_result_count ?? 0;

  return (
    <li className="rounded-lg border border-border-subtle bg-canvas">
      <button
        aria-expanded={expanded}
        className="flex w-full items-center justify-between gap-2.5 rounded-lg px-3 py-2 text-left transition-colors hover:bg-subtle/70 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring-focus"
        data-compact-control="true"
        onClick={() => setExpanded((value) => !value)}
        type="button"
      >
        <div className="flex min-w-0 flex-1 items-center gap-2">
          <Wrench
            aria-hidden="true"
            className="h-3.5 w-3.5 shrink-0 text-text-tertiary"
          />
          <span className="truncate text-xs font-medium text-text-primary">
            {displayName}
          </span>
          <Badge className="shrink-0" variant={statusInfo.variant}>
            {statusInfo.label}
          </Badge>
        </div>
        <div className="flex shrink-0 items-center gap-2 text-[11px] text-text-tertiary">
          {durationLabel ? (
            <span className="tabular-nums">{durationLabel}</span>
          ) : null}
          <ChevronRight
            aria-hidden="true"
            className={cn(
              "h-3.5 w-3.5 transition-transform duration-150",
              expanded && "rotate-90",
            )}
          />
        </div>
      </button>

      {expanded ? (
        <div className="space-y-3 border-t border-border-subtle bg-subtle/35 px-3.5 py-3 text-xs">
          {details.isPending ? (
            <div className="space-y-2" role="status">
              <span className="sr-only">正在读取步骤详情…</span>
              <Skeleton className="h-4 w-1/2" />
              <Skeleton className="h-4 w-3/4" />
            </div>
          ) : details.isError ? (
            <InlineAlert
              action={
                <Button
                  onClick={() => void details.refetch()}
                  size="xs"
                  variant="outline"
                >
                  <RefreshCw aria-hidden="true" className="h-3 w-3" />
                  重试
                </Button>
              }
              description="步骤详情加载失败，请重试。"
              variant="danger"
            />
          ) : details.data && skillCall ? (
            <>
              {skillProjection ? (
                <SafeSkillProjection
                  projection={skillProjection}
                  sessionId={sessionId}
                />
              ) : (
                <InlineAlert
                  description="该技能调用缺少服务端安全投影。普通用户详情不会回退展示原始参数、输出或日志。"
                  variant="warning"
                />
              )}
              <StepArtifactList
                artifacts={artifacts}
                onPreviewFile={onPreviewFile}
                sessionId={sessionId}
              />
            </>
          ) : details.data ? (
            <>
              <div className="space-y-1.5">
                <div className="text-[11px] font-semibold text-text-secondary">
                  关键参数
                </div>
                {businessSummary ? (
                  <div className="rounded-lg border border-border-subtle bg-canvas px-2.5 py-2 text-xs leading-relaxed text-text-primary [&_table]:text-xs [&_pre]:text-[11px] overflow-x-auto">
                    <MarkdownContent text={businessSummary} />
                  </div>
                ) : null}
                {formattedArguments.length > 0 ? (
                  <FormattedKeyValueGrid items={formattedArguments} />
                ) : null}
                {!businessSummary &&
                formattedArguments.length === 0 &&
                hiddenArgumentCount > 0 ? (
                  <p className="text-[11px] text-text-tertiary">
                    另有 {hiddenArgumentCount} 个内部参数未向普通用户展示。
                  </p>
                ) : null}
                {!businessSummary &&
                formattedArguments.length === 0 &&
                hiddenArgumentCount === 0 ? (
                  <p className="text-text-tertiary">无额外可展示参数。</p>
                ) : null}
              </div>

              {details.data.safe_sandbox_projection ? (
                <SafeSandboxCodePreview
                  projection={details.data.safe_sandbox_projection}
                />
              ) : null}

              {outcome && outcomeStatusInfo ? (
                <div className="space-y-1.5 border-t border-border-subtle pt-2.5">
                  <div className="flex flex-wrap items-center gap-2">
                    <span className="text-[11px] font-semibold text-text-secondary">
                      执行结果
                    </span>
                    <Badge variant={outcomeStatusInfo.variant}>
                      {outcomeStatusInfo.label}
                    </Badge>
                    {details.data.truncated || outcome.truncated ? (
                      <span className="text-[11px] text-text-tertiary">
                        部分结果已省略展示
                      </span>
                    ) : null}
                  </div>
                  {outcomeSummary ? (
                    <div className="rounded-lg border border-border-subtle bg-canvas px-2.5 py-2 text-xs leading-relaxed text-text-primary [&_table]:text-xs [&_pre]:text-[11px] overflow-x-auto">
                      <MarkdownContent text={outcomeSummary} />
                    </div>
                  ) : null}
                  {formattedResults.length > 0 ? (
                    <FormattedKeyValueGrid items={formattedResults} />
                  ) : null}
                  {hiddenResultCount > 0 ? (
                    <p className="text-[11px] text-text-tertiary">
                      另有 {hiddenResultCount} 个内部结果字段未向普通用户展示。
                    </p>
                  ) : null}
                  {outcome.status === "ok" &&
                  !outcomeSummary &&
                  formattedResults.length === 0 &&
                  hiddenResultCount === 0 ? (
                    <p className="text-text-tertiary">无额外可展示结果。</p>
                  ) : null}
                </div>
              ) : (
                <p className="text-text-tertiary">该步骤尚未返回最终结果。</p>
              )}

              <StepArtifactList
                artifacts={artifacts}
                onPreviewFile={onPreviewFile}
                sessionId={sessionId}
              />
            </>
          ) : null}
        </div>
      ) : null}
    </li>
  );
}

/** 嵌套协作任务卡片（替代旧独立 SubagentExecutionPanel）：隐藏底层 slug/run_id，按需懒加载详情与工具步骤。 */
function NestedSubagentTaskRow({
  onPreviewFile,
  sessionId,
  task,
}: {
  onPreviewFile?: (target: FilePreviewTarget) => void;
  sessionId: string;
  task: SubagentTaskSummary;
}) {
  const [expanded, setExpanded] = useState(false);
  // 仅在用户主动展开协作任务详情时按需请求子任务详情与步骤列表。
  const detailQuery = useRunDetails(sessionId, task.sub_run_id, expanded);
  const toolCallsQuery = useRunToolCalls(sessionId, task.sub_run_id, expanded);
  const toolCalls = (toolCallsQuery.data?.pages ?? []).flatMap(
    (page) => page.items,
  );
  const inputInteractions = detailQuery.data?.input_interactions ?? [];
  const badge = subagentStatusBadge(task.status);

  const durationMs =
    task.first_started_at && task.finished_at
      ? Date.parse(task.finished_at) - Date.parse(task.first_started_at)
      : null;
  const durationLabel = formatDurationMs(
    durationMs !== null && !Number.isNaN(durationMs) ? durationMs : null,
  );

  return (
    <li className="rounded-lg border border-border-subtle bg-canvas">
      <div className="flex flex-wrap items-start justify-between gap-2 px-3 py-2.5">
        <div className="min-w-0 flex-1 space-y-1">
          <div className="flex flex-wrap items-center gap-2">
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
          {task.error_code ? (
            <p className="text-xs text-danger">
              {runFailureReason(task.error_code)}
            </p>
          ) : null}
        </div>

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

              {toolCalls.length === 0 && inputInteractions.length === 0 ? (
                <p className="text-text-tertiary">
                  该协作任务暂无执行步骤或问答记录。
                </p>
              ) : toolCalls.length > 0 ? (
                <div className="space-y-1.5">
                  <h4 className="text-[11px] font-semibold text-text-secondary">
                    执行步骤
                  </h4>
                  <ol className="space-y-1.5">
                    {toolCalls.map((call) => (
                      <ToolStepRow
                        call={call}
                        key={call.id}
                        onPreviewFile={onPreviewFile}
                        runId={task.sub_run_id}
                        sessionId={sessionId}
                      />
                    ))}
                  </ol>
                </div>
              ) : null}
            </>
          )}
        </div>
      ) : null}
    </li>
  );
}

export interface ExecutionProgressAccordionProps {
  disclosure?: ReasoningDisclosure;
  hasAnswerText?: boolean;
  hasReasoning?: boolean;
  liveReasoningRounds?: readonly ReasoningRound[];
  onPreviewFile?: (target: FilePreviewTarget) => void;
  run: Run | null;
  runEvents?: readonly RunEvent[];
  sessionId: string;
  status: RunStatus | null;
  subagentTasks: SubagentTaskSummary[];
}

const EMPTY_REASONING_ROUNDS: readonly ReasoningRound[] = [];
const EMPTY_RUN_EVENTS: readonly RunEvent[] = [];

/**
 * 去工程化的消息内折叠进度与思考时间线（统一呈现思考轮次、工具步骤与协作任务）：
 * - 运行态：品牌绿轻脉冲指示点 + 业务化当前步骤文案；
 * - 完成态：自动收起为单行紧凑摘要（步骤数 · 工具业务名 · 耗时），按需展开按轮次交错的时间线；
 * - 所有步骤详情、思考轮次与子智能体详情均按需懒加载，技能工具严格坚守 SafeSkillProjection 安全门禁。
 */
export const ExecutionProgressAccordion = memo(function ExecutionProgressAccordion({
  disclosure,
  hasAnswerText = false,
  hasReasoning = false,
  liveReasoningRounds = EMPTY_REASONING_ROUNDS,
  onPreviewFile,
  run,
  runEvents = EMPTY_RUN_EVENTS,
  sessionId,
  status,
  subagentTasks,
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
    (!isActive && !hasSteps && (status === "completed" || !hasAnyReasoning))
  ) {
    return null;
  }

  const stepNames = toolCalls.map((call) =>
    resolveToolDisplayName(call, approvalDisplayNames.get(call.id)),
  );
  const activeCalls = toolCalls.filter((call) => !isTerminalToolStatus(call.status));

  let summaryText: string;
  if (!hasSteps && hasAnyReasoning) {
    summaryText = "思考过程";
  } else if (isActive) {
    if (status === "cancelling") {
      summaryText = "正在停止当前任务…";
    } else if (
      status === "waiting_for_approval" ||
      (run.pending_subagent_approvals?.length ?? 0) > 0
    ) {
      const firstApproval =
        run.pending_approvals[0] ?? run.pending_subagent_approvals?.[0];
      const approvalName = firstApproval
        ? resolveToolDisplayName(firstApproval)
        : null;
      summaryText = approvalName
        ? `等待确认操作「${approvalName}」`
        : "等待确认操作…";
    } else if (
      status === "waiting_for_input" ||
      (run.pending_subagent_inputs?.length ?? 0) > 0
    ) {
      summaryText = "等待补充信息…";
    } else if (status === "waiting_for_subagents" || subagentTasks.length > 0) {
      summaryText = `正在协调 ${Math.max(subagentTasks.length, 1)} 个协作任务…`;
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
    } else if (toolCalls.length > 0) {
      summaryText = `已执行 ${toolCalls.length} 个步骤，正在整理回复…`;
    } else {
      summaryText = "正在思考与生成回复…";
    }
  } else {
    const totalSteps = toolCalls.length + subagentTasks.length;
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
                    status === "waiting_for_approval"
                      ? "bg-warning"
                      : status === "waiting_for_input"
                        ? "bg-info"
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
                onPreviewFile={onPreviewFile}
                onRefetchReasoning={() => void reasoningQuery.refetch()}
                onRefetchToolCalls={() => void callsQuery.refetch()}
                reasoningRounds={mergedReasoningRounds}
                runId={run.id}
                sessionId={sessionId}
                toolCalls={toolCalls}
              />

              {subagentTasks.length > 0 ? (
                <div className="space-y-2">
                  <div className="flex items-center gap-1.5 text-[11px] font-semibold text-text-secondary">
                    <Layers aria-hidden="true" className="h-3.5 w-3.5" />
                    <span>协作任务（{subagentTasks.length}）</span>
                  </div>
                  <ul aria-label="协作任务列表" className="space-y-2">
                    {subagentTasks.map((task) => (
                      <NestedSubagentTaskRow
                        key={task.sub_run_id}
                        onPreviewFile={onPreviewFile}
                        sessionId={sessionId}
                        task={task}
                      />
                    ))}
                  </ul>
                </div>
              ) : null}
            </div>
          </CollapsibleContent>
        ) : null}
      </Collapsible>
    </section>
  );
});
