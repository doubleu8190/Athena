import { ArrowDown, ArrowUp, Plus, Trash2 } from "lucide-react";
import { useState } from "react";

import { Button, Input } from "../../shared/ui";

export interface PlanStepItem {
  id: string;
  title: string;
  description?: string;
  enabled?: boolean;
}

export interface PlanReviewCardProps {
  title?: string;
  initialSteps: PlanStepItem[];
  disabled?: boolean;
  onConfirm: (steps: PlanStepItem[]) => void;
  onReject: () => void;
}

export function PlanReviewCard({
  disabled = false,
  initialSteps,
  onConfirm,
  onReject,
  title = "执行计划审阅",
}: PlanReviewCardProps) {
  const [steps, setSteps] = useState<PlanStepItem[]>(() =>
    initialSteps.map((step, index) => ({
      description: step.description ?? "",
      enabled: step.enabled ?? true,
      id: step.id || `step_${index + 1}`,
      title: step.title ?? "",
    })),
  );

  const moveStep = (index: number, delta: -1 | 1) => {
    const target = index + delta;
    if (target < 0 || target >= steps.length) return;
    const next = [...steps];
    const [moved] = next.splice(index, 1);
    next.splice(target, 0, moved);
    setSteps(next);
  };

  const updateTitle = (index: number, nextTitle: string) => {
    setSteps((prev) =>
      prev.map((step, idx) =>
        idx === index ? { ...step, title: nextTitle } : step,
      ),
    );
  };

  const removeStep = (index: number) => {
    setSteps((prev) => prev.filter((_, idx) => idx !== index));
  };

  const addStep = () => {
    setSteps((prev) => [
      ...prev,
      {
        description: "",
        enabled: true,
        id: `step_${Date.now()}`,
        title: "",
      },
    ]);
  };

  return (
    <div className="space-y-3 rounded-xl border border-border-subtle bg-canvas p-4">
      <div className="flex items-center justify-between">
        <h3 className="text-sm font-semibold text-text-primary">{title}</h3>
        <Button
          disabled={disabled}
          onClick={addStep}
          size="sm"
          variant="secondary"
        >
          <Plus aria-hidden="true" className="mr-1 h-3.5 w-3.5" />
          新增步骤
        </Button>
      </div>

      <ol className="space-y-2">
        {steps.map((step, idx) => (
          <li
            className="flex items-center gap-2 rounded-lg border border-border-subtle bg-subtle/40 px-2.5 py-2"
            key={step.id}
          >
            <span className="w-5 text-center text-xs font-medium text-text-tertiary">
              {idx + 1}
            </span>
            <Input
              className="flex-1"
              disabled={disabled}
              onChange={(e) => updateTitle(idx, e.target.value)}
              placeholder="输入步骤名称"
              value={step.title}
            />
            <button
              aria-label="上移步骤"
              className="rounded p-1 text-text-secondary hover:bg-subtle disabled:opacity-40"
              disabled={disabled || idx === 0}
              onClick={() => moveStep(idx, -1)}
              type="button"
            >
              <ArrowUp aria-hidden="true" className="h-3.5 w-3.5" />
            </button>
            <button
              aria-label="下移步骤"
              className="rounded p-1 text-text-secondary hover:bg-subtle disabled:opacity-40"
              disabled={disabled || idx === steps.length - 1}
              onClick={() => moveStep(idx, 1)}
              type="button"
            >
              <ArrowDown aria-hidden="true" className="h-3.5 w-3.5" />
            </button>
            <button
              aria-label="删除步骤"
              className="rounded p-1 text-text-secondary hover:bg-subtle hover:text-status-danger disabled:opacity-40"
              disabled={disabled || steps.length <= 1}
              onClick={() => removeStep(idx)}
              type="button"
            >
              <Trash2 aria-hidden="true" className="h-3.5 w-3.5" />
            </button>
          </li>
        ))}
      </ol>

      <div className="flex items-center justify-end gap-2">
        <Button
          disabled={disabled}
          onClick={onReject}
          size="sm"
          variant="secondary"
        >
          驳回重规划
        </Button>
        <Button
          disabled={disabled || steps.length === 0}
          onClick={() => onConfirm(steps)}
          size="sm"
        >
          确认并执行
        </Button>
      </div>
    </div>
  );
}
