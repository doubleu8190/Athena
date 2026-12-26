import type { StudioCheckpointDiffResponse } from "../types";

export interface StateDiffViewerProps {
  diff: StudioCheckpointDiffResponse | null;
  loading?: boolean;
}

const BADGE_CLASS: Record<string, string> = {
  ADDED: "bg-emerald-500/10 text-emerald-700",
  MODIFIED: "bg-amber-500/10 text-amber-700",
  REMOVED: "bg-red-500/10 text-red-700",
  UNCHANGED: "bg-slate-500/10 text-slate-600",
};

export function StateDiffViewer({ diff, loading }: StateDiffViewerProps) {
  if (loading) {
    return (
      <div className="rounded-xl border border-border-subtle bg-canvas p-4 text-xs text-text-secondary">
        正在加载 Channel Diff…
      </div>
    );
  }
  if (!diff) {
    return (
      <div className="rounded-xl border border-border-subtle bg-canvas p-4 text-xs text-text-secondary">
        选择左侧任意 Checkpoint 查看与父节点的 Channel State Diff
      </div>
    );
  }

  return (
    <div className="flex flex-col gap-2 rounded-xl border border-border-subtle bg-canvas p-3 text-xs">
      <div className="flex items-center justify-between">
        <span className="font-semibold text-text-primary">
          State Diff · S{diff.superstep}
        </span>
        <span className="font-mono text-[10px] text-text-secondary">
          vs {diff.compare_to_checkpoint_id ?? "INITIAL"}
        </span>
      </div>
      <div className="divide-y divide-border-subtle rounded-lg border border-border-subtle">
        {diff.diffs.map((entry) => (
          <div className="p-2.5" key={entry.channel}>
            <div className="flex items-center justify-between gap-2">
              <span className="font-mono text-[11px] font-medium text-text-primary">
                {entry.channel}
              </span>
              <span
                className={`rounded px-1.5 py-0.5 text-[10px] font-medium ${BADGE_CLASS[entry.status] ?? ""}`}
              >
                {entry.status}
              </span>
            </div>
            {entry.status !== "UNCHANGED" && (
              <div className="mt-2 grid grid-cols-2 gap-2 font-mono text-[10px]">
                <pre className="max-h-[120px] overflow-auto rounded bg-red-50/70 p-2 text-red-900">
                  {JSON.stringify(entry.before ?? null, null, 2)}
                </pre>
                <pre className="max-h-[120px] overflow-auto rounded bg-emerald-50/70 p-2 text-emerald-900">
                  {JSON.stringify(entry.after ?? null, null, 2)}
                </pre>
              </div>
            )}
          </div>
        ))}
      </div>
    </div>
  );
}
