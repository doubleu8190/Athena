import { ChevronRight, Eye, RefreshCw, Wrench } from "lucide-react";
import { useState } from "react";

import { formatBytes } from "../../shared/lib/format";
import { Badge, Button, InlineAlert, Skeleton, cn } from "../../shared/ui";
import { MarkdownContent } from "../../shared/ui/MarkdownContent";
import {
  canInlinePreviewFile,
  fileDisplayName,
  type FilePreviewTarget,
} from "../files/model";
import { SessionFileDownloadButton } from "../files/SessionFileDownloadButton";
import { useToolCallDetail } from "./hooks";
import {
  isSkillTool,
  resolveToolDisplayName,
  type FormattedToolArgument,
  type RunToolCallSummary,
  type ToolOutcomeStatus,
} from "./model";
import { SafeSandboxCodePreview } from "./SafeSandboxCodePreview";
import { SafeSkillProjection } from "./SafeSkillProjection";

export function formatDurationMs(durationMs: number | null): string | null {
  if (durationMs === null || durationMs < 0 || Number.isNaN(durationMs)) {
    return null;
  }
  if (durationMs < 1_000) {
    return `${Math.round(durationMs)} ms`;
  }
  if (durationMs < 60_000) {
    return `${(durationMs / 1_000).toFixed(1)}s`;
  }
  const totalSeconds = Math.floor(durationMs / 1_000);
  const minutes = Math.floor(totalSeconds / 60);
  const seconds = totalSeconds % 60;
  return `${minutes}m ${String(seconds).padStart(2, "0")}s`;
}

export function isTerminalToolStatus(status: string): boolean {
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

export function toolStatusBadge(status: string): {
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
