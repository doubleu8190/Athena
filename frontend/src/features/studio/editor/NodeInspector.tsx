import { Plus, Trash2 } from "lucide-react";
import { useId } from "react";

import { Button } from "../../../shared/ui/Button";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "../../../shared/ui/Select";
import type { NodeSpec, StudioCatalogResponse } from "../types";

export interface NodeInspectorProps {
  node: NodeSpec | null;
  allNodeIds?: string[];
  catalog?: StudioCatalogResponse;
  isEntry: boolean;
  readOnly?: boolean;
  onSetEntry: (nodeId: string) => void;
  onChangeNode: (updated: NodeSpec) => void;
  onDeleteNode: (nodeId: string) => void;
}

interface RouterCase {
  id: string;
  expr: string;
  target: string;
}

const NO_MODEL_PROFILE_VALUE = "__default__";
const NO_PROMPT_VERSION_VALUE = "__none__";
const NO_SUBGRAPH_VALUE = "__none__";

export function NodeInspector({
  node,
  allNodeIds = [],
  catalog,
  isEntry,
  readOnly = false,
  onSetEntry,
  onChangeNode,
  onDeleteNode,
}: NodeInspectorProps) {
  const fieldId = useId();

  if (!node) {
    return (
      <div className="flex h-full items-center justify-center rounded-xl border border-border-subtle bg-canvas p-4 text-xs text-text-secondary">
        选择画布中的节点以编辑属性
      </div>
    );
  }

  const cfg = node.config ?? {};
  const policy = node.policy ?? {};
  const budgets = (policy.budgets as Record<string, unknown> | undefined) ?? {};
  const cases = (Array.isArray(cfg.cases) ? cfg.cases : []) as RouterCase[];
  const defaultTarget =
    typeof cfg.default_target === "string" ? cfg.default_target : "__END__";
  const targetOptions = [
    "__END__",
    ...allNodeIds.filter((id) => id !== node.id),
  ];

  function patchConfig(patch: Record<string, unknown>) {
    onChangeNode({ ...node!, config: { ...cfg, ...patch } });
  }

  function patchPolicy(patch: Record<string, unknown>) {
    onChangeNode({ ...node!, policy: { ...policy, ...patch } });
  }

  function patchBudgets(patch: Record<string, unknown>) {
    patchPolicy({ budgets: { ...budgets, ...patch } });
  }

  const configText = JSON.stringify(cfg, null, 2);

  return (
    <div className="flex h-full flex-col gap-3 overflow-y-auto rounded-xl border border-border-subtle bg-canvas p-3 text-xs">
      <div className="flex items-center justify-between">
        <div>
          <div className="font-semibold text-text-primary">{node.id}</div>
          <div className="text-[10px] text-text-secondary">{node.type}</div>
        </div>
        {!readOnly && (
          <Button
            aria-label="删除节点"
            onClick={() => onDeleteNode(node.id)}
            size="sm"
            variant="ghost"
          >
            <Trash2 className="h-3.5 w-3.5 text-red-500" />
          </Button>
        )}
      </div>

      <label className="flex flex-col gap-1">
        <span className="text-text-secondary">显示名称</span>
        <input
          className="rounded-lg border border-border-subtle bg-canvas px-2.5 py-1.5 text-xs text-text-primary"
          disabled={readOnly}
          onChange={(e) => onChangeNode({ ...node, label: e.target.value })}
          value={node.label ?? ""}
        />
      </label>

      {!readOnly && !isEntry && (
        <Button onClick={() => onSetEntry(node.id)} size="sm" variant="secondary">
          设为入口节点 (ENTRY)
        </Button>
      )}

      {node.type === "branch_router_node" && (
        <div className="flex flex-col gap-2 rounded-lg border border-border-subtle bg-surface-subtle/30 p-2.5">
          <div className="flex items-center justify-between">
            <span className="font-medium text-text-primary">CEL 条件路由</span>
            {!readOnly && (
              <button
                className="inline-flex items-center gap-0.5 text-[11px] text-brand hover:underline"
                onClick={() =>
                  patchConfig({
                    cases: [
                      ...cases,
                      {
                        id: `case_${cases.length + 1}`,
                        expr: "state.risk_level == 'HIGH'",
                        target: "__END__",
                      },
                    ],
                  })
                }
                type="button"
              >
                <Plus className="h-3 w-3" />
                新增条件
              </button>
            )}
          </div>
          {cases.map((c, idx) => (
            <div
              className="flex flex-col gap-1 rounded border border-border-subtle bg-canvas p-2"
              key={`${c.id}-${idx}`}
            >
              <div className="flex items-center justify-between gap-1">
                <input
                  aria-label={`条件表达式 ${idx + 1}`}
                  className="min-w-0 flex-1 rounded border border-border-subtle px-1.5 py-1 font-mono text-[10px]"
                  disabled={readOnly}
                  onChange={(e) => {
                    const next = cases.map((item, i) =>
                      i === idx ? { ...item, expr: e.target.value } : item,
                    );
                    patchConfig({ cases: next });
                  }}
                  placeholder="state.risk_level == 'HIGH'"
                  value={c.expr ?? ""}
                />
                {!readOnly && (
                  <button
                    aria-label={`删除条件 ${idx + 1}`}
                    className="text-red-500"
                    onClick={() =>
                      patchConfig({ cases: cases.filter((_, i) => i !== idx) })
                    }
                    type="button"
                  >
                    <Trash2 className="h-3 w-3" />
                  </button>
                )}
              </div>
              <Select
                disabled={readOnly}
                onValueChange={(value) => {
                  const next = cases.map((item, i) =>
                    i === idx ? { ...item, target: value } : item,
                  );
                  patchConfig({ cases: next });
                }}
                value={c.target ?? "__END__"}
              >
                <SelectTrigger
                  aria-label={`条件目标 ${idx + 1}`}
                  className="font-mono"
                >
                  <SelectValue />
                </SelectTrigger>
                <SelectContent>
                  {targetOptions.map((t) => (
                    <SelectItem key={t} value={t}>
                      → {t}
                    </SelectItem>
                  ))}
                </SelectContent>
              </Select>
            </div>
          ))}
          <div className="flex flex-col gap-1">
            <label
              className="text-[11px] text-text-secondary"
              htmlFor={`${fieldId}-default-target`}
            >
              默认目标 (default_target)
            </label>
            <Select
              disabled={readOnly}
              onValueChange={(value) =>
                patchConfig({ default_target: value })
              }
              value={defaultTarget}
            >
              <SelectTrigger
                aria-label="默认目标"
                className="font-mono"
                id={`${fieldId}-default-target`}
              >
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                {targetOptions.map((t) => (
                  <SelectItem key={t} value={t}>
                    {t}
                  </SelectItem>
                ))}
              </SelectContent>
            </Select>
          </div>
        </div>
      )}

      {node.type === "llm_node" && (
        <div className="flex flex-col gap-2 rounded-lg border border-border-subtle bg-surface-subtle/30 p-2.5">
          <div className="font-medium text-text-primary">模型与提示词</div>
          <Select
            disabled={readOnly}
            onValueChange={(value) =>
              patchConfig({
                model_profile_id:
                  value === NO_MODEL_PROFILE_VALUE ? undefined : value,
              })
            }
            value={
              typeof cfg.model_profile_id === "string" && cfg.model_profile_id
                ? cfg.model_profile_id
                : NO_MODEL_PROFILE_VALUE
            }
          >
            <SelectTrigger aria-label="模型">
              <SelectValue placeholder="默认模型" />
            </SelectTrigger>
            <SelectContent>
              <SelectItem value={NO_MODEL_PROFILE_VALUE}>默认模型</SelectItem>
              {(catalog?.model_profiles ?? []).map((p) => (
                <SelectItem key={p.id} value={p.id}>
                  {p.name} ({p.model})
                </SelectItem>
              ))}
            </SelectContent>
          </Select>
          <Select
            disabled={readOnly}
            onValueChange={(value) =>
              patchConfig({
                prompt_version_id:
                  value === NO_PROMPT_VERSION_VALUE ? undefined : value,
              })
            }
            value={
              typeof cfg.prompt_version_id === "string" && cfg.prompt_version_id
                ? cfg.prompt_version_id
                : NO_PROMPT_VERSION_VALUE
            }
          >
            <SelectTrigger aria-label="提示词版本">
              <SelectValue placeholder="不绑定提示词版本" />
            </SelectTrigger>
            <SelectContent>
              <SelectItem value={NO_PROMPT_VERSION_VALUE}>
                不绑定提示词版本
              </SelectItem>
              {(catalog?.prompt_versions ?? []).map((p) => (
                <SelectItem key={p.id} value={p.id}>
                  {p.kind} · {p.id.slice(0, 12)}
                </SelectItem>
              ))}
            </SelectContent>
          </Select>
        </div>
      )}

      {node.type === "subgraph_node" && (
        <div className="flex flex-col gap-2 rounded-lg border border-border-subtle bg-surface-subtle/30 p-2.5">
          <div className="font-medium text-text-primary">目标子图</div>
          <Select
            disabled={readOnly}
            onValueChange={(value) =>
              patchConfig({
                graph_slug:
                  value === NO_SUBGRAPH_VALUE ? undefined : value,
              })
            }
            value={
              typeof cfg.graph_slug === "string" && cfg.graph_slug
                ? cfg.graph_slug
                : NO_SUBGRAPH_VALUE
            }
          >
            <SelectTrigger aria-label="目标子图" className="font-mono">
              <SelectValue placeholder="选择已发布子图" />
            </SelectTrigger>
            <SelectContent>
              <SelectItem value={NO_SUBGRAPH_VALUE}>选择已发布子图</SelectItem>
              {(catalog?.published_graphs ?? []).map((g) => (
                <SelectItem key={g.id} value={g.slug}>
                  {g.name} ({g.slug})
                </SelectItem>
              ))}
            </SelectContent>
          </Select>
        </div>
      )}

      <div className="flex flex-col gap-2 rounded-lg border border-border-subtle bg-surface-subtle/30 p-2.5">
        <div className="font-medium text-text-primary">CapabilityPolicy 策略</div>
        <label className="flex flex-col gap-0.5 text-[11px]">
          <span className="text-text-secondary">allowed_tools (逗号分隔)</span>
          <input
            className="rounded border border-border-subtle bg-canvas px-2 py-1 font-mono text-[10px]"
            disabled={readOnly}
            onChange={(e) => {
              const list = e.target.value
                .split(",")
                .map((s) => s.trim())
                .filter(Boolean);
              patchPolicy({ allowed_tools: list.length > 0 ? list : undefined });
            }}
            placeholder="mcp:enterprise_payroll:*"
            value={
              Array.isArray(policy.allowed_tools)
                ? policy.allowed_tools.join(", ")
                : ""
            }
          />
        </label>
        <div className="grid grid-cols-2 gap-1.5 text-[11px]">
          <label className="flex flex-col gap-0.5">
            <span className="text-text-secondary">max_tokens</span>
            <input
              className="rounded border border-border-subtle bg-canvas px-2 py-1 font-mono text-[10px]"
              disabled={readOnly}
              onChange={(e) =>
                patchBudgets({
                  max_tokens: e.target.value ? Number(e.target.value) : undefined,
                })
              }
              type="number"
              value={typeof budgets.max_tokens === "number" ? budgets.max_tokens : ""}
            />
          </label>
          <label className="flex flex-col gap-0.5">
            <span className="text-text-secondary">max_fan_out</span>
            <input
              className="rounded border border-border-subtle bg-canvas px-2 py-1 font-mono text-[10px]"
              disabled={readOnly}
              onChange={(e) =>
                patchBudgets({
                  max_fan_out: e.target.value ? Number(e.target.value) : undefined,
                })
              }
              type="number"
              value={typeof budgets.max_fan_out === "number" ? budgets.max_fan_out : ""}
            />
          </label>
        </div>
      </div>

      <label className="flex flex-1 flex-col gap-1">
        <span className="text-text-secondary">节点配置 (JSON)</span>
        <textarea
          className="min-h-[140px] flex-1 rounded-lg border border-border-subtle bg-surface-subtle/30 p-2 font-mono text-[11px] text-text-primary"
          defaultValue={configText}
          disabled={readOnly}
          key={`${node.id}-${configText}`}
          onBlur={(e) => {
            if (readOnly) return;
            try {
              const parsed = JSON.parse(e.target.value) as Record<string, unknown>;
              onChangeNode({ ...node, config: parsed });
            } catch {
              // 语法错误时保留输入，不破坏原有效配置。
            }
          }}
        />
      </label>
    </div>
  );
}
