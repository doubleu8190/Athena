import { ChevronLeft, ChevronRight } from "lucide-react";

import type { ThreadSiblingBranchRef } from "./threadsApi";

export interface BranchSwitcherProps {
  siblings: ThreadSiblingBranchRef[];
  onSelectBranch: (branchId: string) => void;
  disabled?: boolean;
}

/**
 * 在分叉点用户消息下方渲染兄弟分支切换控件 `< k / n >`。
 */
export function BranchSwitcher({
  disabled = false,
  onSelectBranch,
  siblings,
}: BranchSwitcherProps) {
  if (!siblings || siblings.length <= 1) {
    return null;
  }
  const activeIdx = Math.max(
    0,
    siblings.findIndex((item) => item.is_active),
  );
  const canPrev = activeIdx > 0;
  const canNext = activeIdx < siblings.length - 1;

  return (
    <div
      aria-label="分支切换"
      className="inline-flex items-center gap-0.5 rounded-md border border-border-subtle bg-canvas px-1 py-0.5 text-[11px] text-text-secondary"
    >
      <button
        aria-label="上一分支"
        className="rounded p-0.5 hover:bg-subtle disabled:opacity-35"
        disabled={disabled || !canPrev}
        onClick={() => onSelectBranch(siblings[activeIdx - 1].branch_id)}
        type="button"
      >
        <ChevronLeft aria-hidden="true" className="h-3 w-3" />
      </button>
      <span className="min-w-[2.25rem] text-center font-medium tabular-nums">
        {activeIdx + 1} / {siblings.length}
      </span>
      <button
        aria-label="下一分支"
        className="rounded p-0.5 hover:bg-subtle disabled:opacity-35"
        disabled={disabled || !canNext}
        onClick={() => onSelectBranch(siblings[activeIdx + 1].branch_id)}
        type="button"
      >
        <ChevronRight aria-hidden="true" className="h-3 w-3" />
      </button>
    </div>
  );
}
