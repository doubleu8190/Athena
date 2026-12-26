import { useMemo } from "react";

import type { StudioCheckpointItem } from "../types";

export interface CheckpointTreePanelProps {
  checkpoints: StudioCheckpointItem[];
  selectedId: string | null;
  onSelect: (ck: StudioCheckpointItem) => void;
  onExportToEval?: (ck: StudioCheckpointItem) => void;
  onStartAbEval?: (ck: StudioCheckpointItem) => void;
}

interface TreeRow {
  item: StudioCheckpointItem;
  depth: number;
  isBranchFork: boolean;
  isLastChild: boolean;
}

function buildCheckpointTreeRows(checkpoints: StudioCheckpointItem[]): TreeRow[] {
  const byId = new Map<string, StudioCheckpointItem>();
  for (const ck of checkpoints) {
    byId.set(ck.checkpoint_id, ck);
  }
  const childrenMap = new Map<string, StudioCheckpointItem[]>();
  const roots: StudioCheckpointItem[] = [];
  for (const ck of checkpoints) {
    const parentId = ck.parent_checkpoint_id;
    if (parentId && parentId !== ck.checkpoint_id && byId.has(parentId)) {
      const list = childrenMap.get(parentId) ?? [];
      list.push(ck);
      childrenMap.set(parentId, list);
    } else {
      roots.push(ck);
    }
  }
  const rows: TreeRow[] = [];
  const visited = new Set<string>();

  function visit(
    node: StudioCheckpointItem,
    depth: number,
    isBranchFork: boolean,
    isLastChild: boolean,
  ) {
    if (visited.has(node.checkpoint_id)) {
      return;
    }
    visited.add(node.checkpoint_id);
    rows.push({ item: node, depth, isBranchFork, isLastChild });
    const kids = childrenMap.get(node.checkpoint_id) ?? [];
    kids.forEach((child, idx) => {
      visit(child, depth + 1, kids.length > 1, idx === kids.length - 1);
    });
  }

  roots.forEach((root, idx) =>
    visit(root, 0, roots.length > 1, idx === roots.length - 1),
  );
  return rows;
}

export function CheckpointTreePanel({
  checkpoints,
  selectedId,
  onSelect,
  onExportToEval,
  onStartAbEval,
}: CheckpointTreePanelProps) {
  const treeRows = useMemo(
    () => buildCheckpointTreeRows(checkpoints),
    [checkpoints],
  );

  return (
    <div className="flex flex-col gap-2 rounded-xl border border-border-subtle bg-canvas p-3">
      <div className="text-xs font-semibold text-text-primary">
        Checkpoint DAG ({checkpoints.length})
      </div>
      {treeRows.length === 0 ? (
        <div className="text-xs text-text-secondary">暂无 Checkpoint 快照</div>
      ) : (
        <div className="flex max-h-[420px] flex-col gap-1.5 overflow-y-auto">
          {treeRows.map(({ item: ck, depth, isBranchFork, isLastChild }) => {
            const active = ck.checkpoint_id === selectedId;
            return (
              <div
                className={`flex flex-col items-start rounded-lg border px-2.5 py-2 text-left text-xs transition ${
                  active
                    ? "border-brand bg-brand/5"
                    : "border-border-subtle hover:bg-surface-subtle/50"
                }`}
                key={`${ck.checkpoint_ns}-${ck.checkpoint_id}`}
                style={{ marginLeft: `${Math.min(depth, 6) * 14}px` }}
              >
                <button
                  className="flex w-full flex-col items-start text-left"
                  onClick={() => onSelect(ck)}
                  type="button"
                >
                  <div className="flex w-full items-center justify-between gap-2">
                    <span className="font-mono text-[11px] font-medium text-text-primary">
                      {depth > 0 ? (isLastChild ? "└─ " : "├─ ") : ""}
                      S{ck.superstep} · {ck.checkpoint_id.slice(0, 12)}
                      {isBranchFork ? " ⑂" : ""}
                    </span>
                    <span className="rounded bg-surface-subtle px-1.5 py-0.5 text-[10px] text-text-secondary">
                      {ck.status ?? "OK"}
                    </span>
                  </div>
                  <span className="mt-0.5 font-mono text-[10px] text-text-secondary">
                    {ck.checkpoint_ns || "ROOT"}
                    {ck.parent_checkpoint_id
                      ? ` ← ${ck.parent_checkpoint_id.slice(0, 8)}`
                      : ""}
                  </span>
                </button>
                {active && (onExportToEval || onStartAbEval) ? (
                  <div className="mt-2 flex flex-wrap gap-1.5">
                    {onExportToEval ? (
                      <button
                        className="rounded border border-border-subtle bg-canvas px-1.5 py-0.5 text-[10px] text-text-primary hover:bg-surface-subtle"
                        onClick={() => onExportToEval(ck)}
                        type="button"
                      >
                        导出为 Eval 样本
                      </button>
                    ) : null}
                    {onStartAbEval ? (
                      <button
                        className="rounded border border-brand/40 bg-brand/10 px-1.5 py-0.5 text-[10px] text-brand hover:bg-brand/20"
                        onClick={() => onStartAbEval(ck)}
                        type="button"
                      >
                        A/B 分叉评测
                      </button>
                    ) : null}
                  </div>
                ) : null}
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
}
