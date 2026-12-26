import { Plus, Trash2 } from "lucide-react";

import { Button } from "../../../shared/ui/Button";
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
              <select
                aria-label={`条件目标 ${idx + 1}`}
                className="rounded border border-border-subtle bg-canvas px-1.5 py-1 font-mono text-[10px]"
                disabled={readOnly}
                onChange={(e) => {
                  const next = cases.map((item, i) =>
                    i === idx ? { ...item, target: e.target.value } : item,
                  );
                  patchConfig({ cases: next });
                }}
                value={c.target ?? "__END__"}
              >
                {targetOptions.map((t) => (
                  <option key={t} value={t}>
                    → {t}
                  </option>
                ))}
              </select>
            </div>
          ))}
          <label className="flex flex-col gap-1">
            <span className="text-[11px] text-text-secondary">
              默认目标 (default_target)
            </span>
            <select
              aria-label="默认目标"
              className="rounded border border-border-subtle bg-canvas px-1.5 py-1 font-mono text-[10px]"
              disabled={readOnly}
              onChange={(e) => patchConfig({ default_target: e.target.value })}
              value={defaultTarget}
            >
              {targetOptions.map((t) => (
                <option key={t} value={t}>
                  {t}
                </option>
              ))}
            </select>
          </label>
        </div>
      )}

      {node.type === "llm_node" && (
        <div className="flex flex-col gap-2 rounded-lg border border-border-subtle bg-surface-subtle/30 p-2.5">
          <div className="font-medium text-text-primary">模型与提示词</div>
          <select
            className="rounded border border-border-subtle bg-canvas px-1.5 py-1 text-[11px]"
            disabled={readOnly}
            onChange={(e) =>
              patchConfig({ model_profile_id: e.target.value || undefined })
            }
            value={typeof cfg.model_profile_id === "string" ? cfg.model_profile_id : ""}
          >
            <option value="">默认模型</option>
            {(catalog?.model_profiles ?? []).map((p) => (
              <option key={p.id} value={p.id}>
                {p.name} ({p.model})
              </option>
            ))}
          </select>
          <select
            className="rounded border border-border-subtle bg-canvas px-1.5 py-1 text-[11px]"
            disabled={readOnly}
            onChange={(e) =>
              patchConfig({ prompt_version_id: e.target.value || undefined })
            }
            value={typeof cfg.prompt_version_id === "string" ? cfg.prompt_version_id : ""}
          >
            <option value="">不绑定提示词版本</option>
            {(catalog?.prompt_versions ?? []).map((p) => (
              <option key={p.id} value={p.id}>
                {p.kind} · {p.id.slice(0, 12)}
              </option>
            ))}
          </select>
        </div>
      )}

      {node.type === "subgraph_node" && (
        <div className="flex flex-col gap-2 rounded-lg border border-border-subtle bg-surface-subtle/30 p-2.5">
          <div className="font-medium text-text-primary">目标子图</div>
          <select
            className="rounded border border-border-subtle bg-canvas px-1.5 py-1 font-mono text-[10px]"
            disabled={readOnly}
            onChange={(e) =>
              patchConfig({ graph_slug: e.target.value || undefined })
            }
            value={typeof cfg.graph_slug === "string" ? cfg.graph_slug : ""}
          >
            <option value="">选择已发布子图</option>
            {(catalog?.published_graphs ?? []).map((g) => (
              <option key={g.id} value={g.slug}>
                {g.name} ({g.slug})
              </option>
            ))}
          </select>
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
