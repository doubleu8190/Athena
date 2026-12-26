import type { StudioStepMetricItem, StudioTraceEvent } from "../types";

export interface SuperstepTimelineProps {
  metrics: StudioStepMetricItem[];
  events: StudioTraceEvent[];
}

export function SuperstepTimeline({ metrics, events }: SuperstepTimelineProps) {
  return (
    <div className="flex flex-col gap-3 rounded-xl border border-border-subtle bg-canvas p-3">
      <div className="text-xs font-semibold text-text-primary">
        Superstep 时间轴 ({metrics.length} 步)
      </div>
      {metrics.length === 0 ? (
        <div className="text-xs text-text-secondary">暂无步骤指标记录</div>
      ) : (
        <div className="flex flex-col gap-1.5">
          {metrics.map((m) => {
            const depth = m.checkpoint_ns ? m.checkpoint_ns.split("|").length : 0;
            const duration = m.duration_ms ?? 0;
            const barWidth = Math.min(100, Math.max(8, Math.round(duration / 20)));
            return (
              <div
                className="flex flex-col gap-1 rounded-lg border border-border-subtle bg-surface-subtle/30 px-2.5 py-2 text-xs"
                key={m.id}
                style={{ marginLeft: `${depth * 14}px` }}
              >
                <div className="flex items-center justify-between gap-2">
                  <span className="font-medium text-text-primary">
                    S{m.superstep} · {m.node_id}
                  </span>
                  <span className="font-mono text-[10px] text-text-secondary">
                    {duration}ms · in {m.input_tokens ?? 0} / out{" "}
                    {m.output_tokens ?? 0}
                  </span>
                </div>
                <div className="h-1.5 w-full overflow-hidden rounded bg-border-subtle/50">
                  <div
                    className={`h-full rounded ${m.error_code ? "bg-red-500" : "bg-brand"}`}
                    style={{ width: `${barWidth}%` }}
                  />
                </div>
              </div>
            );
          })}
        </div>
      )}

      {events.length > 0 && (
        <div className="mt-2 border-t border-border-subtle pt-2">
          <div className="mb-1.5 text-[11px] font-semibold text-text-secondary">
            实时 trace 事件 ({events.length})
          </div>
          <div className="max-h-[160px] space-y-1 overflow-y-auto font-mono text-[10px]">
            {events.slice(-40).map((e, i) => (
              <div
                className="flex items-center gap-2 rounded bg-surface-subtle/40 px-2 py-1"
                key={`${e.seq}-${i}`}
              >
                <span className="text-brand">{e.event}</span>
                <span className="text-text-secondary">S{e.superstep}</span>
                {e.node_id && (
                  <span className="text-text-primary">{e.node_id}</span>
                )}
              </div>
            ))}
          </div>
        </div>
      )}
    </div>
  );
}
