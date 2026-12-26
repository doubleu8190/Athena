import type { StudioCheckpointItem } from "../types";

export interface CheckpointTreePanelProps {
  checkpoints: StudioCheckpointItem[];
  selectedId: string | null;
  onSelect: (ck: StudioCheckpointItem) => void;
}

export function CheckpointTreePanel({
  checkpoints,
  selectedId,
  onSelect,
}: CheckpointTreePanelProps) {
  return (
    <div className="flex flex-col gap-2 rounded-xl border border-border-subtle bg-canvas p-3">
      <div className="text-xs font-semibold text-text-primary">
        Checkpoint DAG ({checkpoints.length})
      </div>
      {checkpoints.length === 0 ? (
        <div className="text-xs text-text-secondary">暂无 Checkpoint 快照</div>
      ) : (
        <div className="flex max-h-[420px] flex-col gap-1.5 overflow-y-auto">
          {checkpoints.map((ck) => {
            const active = ck.checkpoint_id === selectedId;
            return (
              <button
                className={`flex flex-col items-start rounded-lg border px-2.5 py-2 text-left text-xs transition ${
                  active
                    ? "border-brand bg-brand/5"
                    : "border-border-subtle hover:bg-surface-subtle/50"
                }`}
                key={`${ck.checkpoint_ns}-${ck.checkpoint_id}`}
                onClick={() => onSelect(ck)}
                type="button"
              >
                <div className="flex w-full items-center justify-between gap-2">
                  <span className="font-mono text-[11px] font-medium text-text-primary">
                    S{ck.superstep} · {ck.checkpoint_id.slice(0, 12)}
                  </span>
                  <span className="rounded bg-surface-subtle px-1.5 py-0.5 text-[10px] text-text-secondary">
                    {ck.status ?? "OK"}
                  </span>
                </div>
                <span className="mt-0.5 font-mono text-[10px] text-text-secondary">
                  {ck.checkpoint_ns || "ROOT"}
                </span>
              </button>
            );
          })}
        </div>
      )}
    </div>
  );
}
