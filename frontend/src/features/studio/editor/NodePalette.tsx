import { Plus } from "lucide-react";

import type { NodeCatalogEntry } from "../types";

export interface NodePaletteProps {
  entries: NodeCatalogEntry[];
  disabled?: boolean;
  onAddNode: (entry: NodeCatalogEntry) => void;
}

export function NodePalette({
  entries,
  disabled = false,
  onAddNode,
}: NodePaletteProps) {
  return (
    <div className="flex h-full flex-col gap-2 overflow-y-auto rounded-xl border border-border-subtle bg-canvas p-3">
      <div className="text-xs font-semibold text-text-primary">标准节点目录</div>
      <div className="flex flex-col gap-1.5">
        {entries.map((entry) => (
          <button
            className="flex flex-col items-start rounded-lg border border-border-subtle bg-surface-subtle/40 px-2.5 py-2 text-left transition hover:border-brand/50 hover:bg-brand/5 disabled:cursor-not-allowed disabled:opacity-50"
            disabled={disabled}
            key={entry.type}
            onClick={() => onAddNode(entry)}
            type="button"
          >
            <div className="flex w-full items-center justify-between gap-2">
              <span className="text-xs font-medium text-text-primary">
                {entry.label}
              </span>
              <Plus className="h-3.5 w-3.5 shrink-0 text-text-secondary" />
            </div>
            <span className="mt-0.5 text-[10px] text-text-secondary">
              {entry.type}
            </span>
          </button>
        ))}
      </div>
    </div>
  );
}
