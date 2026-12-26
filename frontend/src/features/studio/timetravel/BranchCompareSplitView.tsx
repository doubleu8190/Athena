import type { StudioStepMetricItem } from "../types";

export interface BranchCompareSplitViewProps {
  leftTitle: string;
  rightTitle: string;
  leftMetrics: StudioStepMetricItem[];
  rightMetrics: StudioStepMetricItem[];
}

export function BranchCompareSplitView({
  leftTitle,
  rightTitle,
  leftMetrics,
  rightMetrics,
}: BranchCompareSplitViewProps) {
  function renderColumn(title: string, items: StudioStepMetricItem[]) {
    return (
      <div className="flex flex-col gap-1.5 rounded-xl border border-border-subtle bg-canvas p-3 text-xs">
        <div className="font-semibold text-text-primary">{title}</div>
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
              </span>
            </div>
          ))
        )}
      </div>
    );
  }

  return (
    <div className="grid grid-cols-1 gap-3 md:grid-cols-2">
      {renderColumn(leftTitle, leftMetrics)}
      {renderColumn(rightTitle, rightMetrics)}
    </div>
  );
}
