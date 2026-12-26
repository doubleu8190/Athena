import type {
  StudioCheckpointDiffResponse,
  StudioStepMetricItem,
} from "../types";
import { StateDiffViewer } from "./StateDiffViewer";

export interface BranchCompareSplitViewProps {
  leftTitle: string;
  rightTitle: string;
  leftMetrics: StudioStepMetricItem[];
  rightMetrics: StudioStepMetricItem[];
  leftOutput?: string | null;
  rightOutput?: string | null;
  stateDiff?: StudioCheckpointDiffResponse | null;
}

interface UsageTotals {
  inputTokens: number;
  cachedInputTokens: number;
  outputTokens: number;
  totalDurationMs: number;
  estimatedCostUsd: number;
}

function summarizeMetrics(items: StudioStepMetricItem[]): UsageTotals {
  let inputTokens = 0;
  let cachedInputTokens = 0;
  let outputTokens = 0;
  let totalDurationMs = 0;
  for (const m of items) {
    inputTokens += m.input_tokens ?? 0;
    cachedInputTokens += m.cached_input_tokens ?? 0;
    outputTokens += m.output_tokens ?? 0;
    totalDurationMs += m.duration_ms ?? 0;
  }
  const estimatedCostUsd =
    ((inputTokens - cachedInputTokens) * 2.5 +
      cachedInputTokens * 0.625 +
      outputTokens * 10) /
    1_000_000;
  return {
    inputTokens,
    cachedInputTokens,
    outputTokens,
    totalDurationMs,
    estimatedCostUsd: Math.max(0, estimatedCostUsd),
  };
}

export function BranchCompareSplitView({
  leftTitle,
  rightTitle,
  leftMetrics,
  rightMetrics,
  leftOutput,
  rightOutput,
  stateDiff,
}: BranchCompareSplitViewProps) {
  function renderColumn(
    title: string,
    items: StudioStepMetricItem[],
    finalOutput?: string | null,
  ) {
    const totals = summarizeMetrics(items);
    return (
      <div className="flex flex-col gap-2 rounded-xl border border-border-subtle bg-canvas p-3 text-xs">
        <div className="flex items-center justify-between gap-2">
          <div className="font-semibold text-text-primary">{title}</div>
          <div className="font-mono text-[10px] text-text-secondary">
            {totals.totalDurationMs}ms · in {totals.inputTokens} / out{" "}
            {totals.outputTokens} · ~${totals.estimatedCostUsd.toFixed(4)}
          </div>
        </div>
        {finalOutput != null && finalOutput !== "" && (
          <div className="rounded-lg border border-border-subtle bg-surface-subtle/40 p-2">
            <div className="mb-1 text-[10px] font-medium text-text-secondary">
              最终输出
            </div>
            <div className="max-h-[120px] overflow-auto whitespace-pre-wrap text-[11px] text-text-primary">
              {finalOutput}
            </div>
          </div>
        )}
        {items.length === 0 ? (
          <div className="text-text-secondary">暂无轨迹数据</div>
        ) : (
          items.map((m) => (
            <div
              className="flex items-center justify-between rounded-lg border border-border-subtle px-2.5 py-1.5"
              key={m.id}
            >
              <span className="font-mono text-[11px]">
                S{m.superstep} · {m.node_id}
              </span>
              <span className="font-mono text-[10px] text-text-secondary">
                {m.duration_ms ?? 0}ms
                {(m.input_tokens ?? 0) + (m.output_tokens ?? 0) > 0
                  ? ` · ${(m.input_tokens ?? 0) + (m.output_tokens ?? 0)} tok`
                  : ""}
              </span>
            </div>
          ))
        )}
      </div>
    );
  }

  return (
    <div className="flex flex-col gap-3">
      <div className="grid grid-cols-1 gap-3 md:grid-cols-2">
        {renderColumn(leftTitle, leftMetrics, leftOutput)}
        {renderColumn(rightTitle, rightMetrics, rightOutput)}
      </div>
      {stateDiff && <StateDiffViewer diff={stateDiff} />}
    </div>
  );
}
