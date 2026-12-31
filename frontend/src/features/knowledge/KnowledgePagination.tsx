import { ChevronRight } from "lucide-react";

import {
  LIST_FOOTER_CLASS,
  PAGE_NAV_BUTTON_CLASS,
  cn,
} from "../../shared/ui";

export function totalPageCount(total: number, pageSize: number): number {
  return Math.max(
    1,
    Math.ceil(Math.max(0, total) / Math.max(1, pageSize)),
  );
}

export function buildPaginationTokens(
  page: number,
  totalPages: number,
): Array<number | "ellipsis-start" | "ellipsis-end"> {
  if (totalPages <= 7) {
    return Array.from({ length: totalPages }, (_, index) => index + 1);
  }
  const tokens: Array<number | "ellipsis-start" | "ellipsis-end"> = [1];
  const windowStart = Math.max(2, page - 1);
  const windowEnd = Math.min(totalPages - 1, page + 1);

  if (windowStart > 2) {
    tokens.push("ellipsis-start");
  }
  for (let current = windowStart; current <= windowEnd; current += 1) {
    tokens.push(current);
  }
  if (windowEnd < totalPages - 1) {
    tokens.push("ellipsis-end");
  }
  tokens.push(totalPages);
  return tokens;
}

export interface KnowledgePaginationProps {
  ariaLabel: string;
  className?: string;
  itemUnit: string;
  onPageChange: (page: number) => void;
  page: number;
  pageSize: number;
  total: number;
}

export function KnowledgePagination({
  ariaLabel,
  className,
  itemUnit,
  onPageChange,
  page,
  pageSize,
  total,
}: KnowledgePaginationProps) {
  const safeTotal = Math.max(0, total);
  const totalPages = totalPageCount(safeTotal, pageSize);
  const safePage = Math.min(Math.max(1, page), totalPages);
  const tokens = buildPaginationTokens(safePage, totalPages);

  return (
    <footer className={cn(LIST_FOOTER_CLASS, "flex-wrap gap-3", className)}>
      <span className="tabular-nums">
        共 {safeTotal} {itemUnit} · 第 {safePage} / {totalPages} 页
      </span>
      <nav aria-label={ariaLabel} className="flex flex-wrap items-center gap-1.5">
        <button
          aria-label="上一页"
          className={cn(PAGE_NAV_BUTTON_CLASS, "[&>svg]:rotate-180")}
          disabled={safePage <= 1}
          onClick={() => onPageChange(safePage - 1)}
          type="button"
        >
          <ChevronRight
            aria-hidden="true"
            focusable="false"
            size={13}
            strokeWidth={1.7}
          />
        </button>

        {tokens.map((token) =>
          typeof token === "number" ? (
            <button
              aria-current={token === safePage ? "page" : undefined}
              aria-label={`第 ${token} 页`}
              className={cn(
                PAGE_NAV_BUTTON_CLASS,
                "min-w-[30px] px-2 font-mono text-xs tabular-nums",
                token === safePage
                  ? "border-brand bg-brand-subtle font-semibold text-brand-hover"
                  : "text-text-secondary hover:text-text-primary",
              )}
              key={token}
              onClick={() => {
                if (token !== safePage) {
                  onPageChange(token);
                }
              }}
              type="button"
            >
              {token}
            </button>
          ) : (
            <span
              aria-hidden="true"
              className="px-1 font-mono text-xs text-text-tertiary select-none"
              key={token}
            >
              …
            </span>
          ),
        )}

        <button
          aria-label="下一页"
          className={PAGE_NAV_BUTTON_CLASS}
          disabled={safePage >= totalPages}
          onClick={() => onPageChange(safePage + 1)}
          type="button"
        >
          <ChevronRight
            aria-hidden="true"
            focusable="false"
            size={13}
            strokeWidth={1.7}
          />
        </button>
      </nav>
    </footer>
  );
}
