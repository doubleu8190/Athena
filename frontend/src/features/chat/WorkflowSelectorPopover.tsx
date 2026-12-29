import { Check, ChevronDown, Workflow } from "lucide-react";
import { memo, useEffect, useId, useState } from "react";

import {
  Badge,
  Popover,
  PopoverContent,
  PopoverTrigger,
  cn,
} from "../../shared/ui";
import { usePublishedWorkflows } from "../workflows/hooks";

export interface WorkflowSelectorPopoverProps {
  disabled?: boolean;
  onChange: (graphVersionId: string | null) => void;
  value: string | null;
}

export const WorkflowSelectorPopover = memo(function WorkflowSelectorPopover({
  disabled = false,
  onChange,
  value,
}: WorkflowSelectorPopoverProps) {
  const [open, setOpen] = useState(false);
  const titleId = useId();
  const workflowsQuery = usePublishedWorkflows();

  useEffect(() => {
    if (disabled && open) {
      setOpen(false);
    }
  }, [disabled, open]);

  const items = workflowsQuery.data?.items ?? [];
  const selected = value
    ? items.find((item) => item.active_version_id === value) ?? null
    : null;
  const triggerLabel = selected ? selected.name : "标准对话";

  return (
    <Popover onOpenChange={setOpen} open={open}>
      <PopoverTrigger asChild>
        <button
          aria-label={`选择工作流：${triggerLabel}`}
          className={cn(
            "inline-flex h-8 min-w-0 max-w-[160px] items-center gap-1.5 rounded-lg border px-2 text-xs font-medium transition-colors",
            "focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring-focus",
            "disabled:cursor-not-allowed disabled:opacity-50",
            value !== null
              ? "border-brand-border bg-brand-subtle text-brand hover:bg-brand-subtle/80"
              : "border-border-default bg-canvas text-text-secondary hover:border-border-strong hover:bg-subtle hover:text-text-primary",
          )}
          data-compact-control="true"
          disabled={disabled}
          title={triggerLabel}
          type="button"
        >
          <Workflow aria-hidden="true" className="h-3.5 w-3.5 shrink-0" />
          <span className="truncate">{triggerLabel}</span>
          <ChevronDown
            aria-hidden="true"
            className="h-3.5 w-3.5 shrink-0 opacity-70"
          />
        </button>
      </PopoverTrigger>

      <PopoverContent
        align="start"
        aria-labelledby={titleId}
        className="w-80 p-2"
        side="top"
      >
        <div className="px-2 py-1.5">
          <h2 className="text-xs font-semibold text-text-primary" id={titleId}>
            选择执行工作流
          </h2>
          <p className="mt-0.5 text-[11px] text-text-secondary">
            新建会话后绑定工作流版本，会话内不可切换
          </p>
        </div>

        <div className="mt-1 flex max-h-72 flex-col gap-1 overflow-y-auto">
          <button
            className={cn(
              "flex items-start justify-between gap-2 rounded-lg px-2.5 py-2 text-left text-xs transition-colors",
              value === null
                ? "bg-brand-subtle text-text-primary"
                : "hover:bg-subtle",
            )}
            onClick={() => {
              onChange(null);
              setOpen(false);
            }}
            type="button"
          >
            <div className="min-w-0">
              <div className="font-medium text-text-primary">标准对话</div>
              <div className="mt-0.5 text-[11px] text-text-secondary">
                通用多轮对话与工具调用流程
              </div>
            </div>
            {value === null && (
              <Check className="mt-0.5 h-3.5 w-3.5 shrink-0 text-brand" />
            )}
          </button>

          {workflowsQuery.isLoading ? (
            <div className="px-2.5 py-3 text-center text-[11px] text-text-tertiary">
              正在加载工作流列表…
            </div>
          ) : workflowsQuery.isError ? (
            <div className="flex flex-col items-center gap-1.5 px-2.5 py-3 text-center text-[11px] text-danger">
              <span>加载工作流列表失败</span>
              <button
                className="rounded border border-danger-border px-2 py-0.5 text-[11px] font-medium text-danger hover:bg-danger-bg"
                onClick={() => void workflowsQuery.refetch()}
                type="button"
              >
                重试
              </button>
            </div>
          ) : items.length === 0 ? (
            <div className="px-2.5 py-3 text-center text-[11px] text-text-tertiary">
              暂无已发布的自定义工作流
            </div>
          ) : (
            items.map((item) => {
              const isSelected = value === item.active_version_id;
              return (
                <button
                  className={cn(
                    "flex items-start justify-between gap-2 rounded-lg px-2.5 py-2 text-left text-xs transition-colors",
                    isSelected
                      ? "bg-brand-subtle text-text-primary"
                      : "hover:bg-subtle",
                  )}
                  key={item.active_version_id}
                  onClick={() => {
                    onChange(item.active_version_id);
                    setOpen(false);
                  }}
                  type="button"
                >
                  <div className="min-w-0">
                    <div className="flex flex-wrap items-center gap-1.5">
                      <span className="truncate font-medium text-text-primary">
                        {item.name}
                      </span>
                      <Badge className="px-1.5 py-0 text-[10px]" variant="neutral">
                        {item.node_count} 节点
                      </Badge>
                      {item.has_human_task && (
                        <Badge className="px-1.5 py-0 text-[10px]" variant="warning">
                          人工审阅
                        </Badge>
                      )}
                    </div>
                    {item.description && (
                      <div className="mt-0.5 line-clamp-2 text-[11px] text-text-secondary">
                        {item.description}
                      </div>
                    )}
                  </div>
                  {isSelected && (
                    <Check className="mt-0.5 h-3.5 w-3.5 shrink-0 text-brand" />
                  )}
                </button>
              );
            })
          )}
        </div>
      </PopoverContent>
    </Popover>
  );
});
