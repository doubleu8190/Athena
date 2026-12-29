import { useState } from "react";
import {
  Badge,
  Button,
  InlineAlert,
  Input,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  Textarea,
} from "../../shared/ui";
import { validateEvalAssertions } from "./api";
import type { EvalCaseGraderDef } from "./model";

export interface TrajectoryAssertionEditorProps {
  value: EvalCaseGraderDef[];
  onChange: (next: EvalCaseGraderDef[]) => void;
}

const RULE_OPTIONS = [
  "node_visited",
  "node_not_visited",
  "node_order",
  "subgraph_visited",
  "max_supersteps",
  "max_cost_usd",
  "interrupt_assertion",
  "channel_schema_valid",
  "cel_assertion",
] as const;

export function TrajectoryAssertionEditor({
  value,
  onChange,
}: TrajectoryAssertionEditorProps) {
  const [rule, setRule] = useState<string>("cel_assertion");
  const [name, setName] = useState("");
  const [exprOrValue, setExprOrValue] = useState("");
  const [validationMsg, setValidationMsg] = useState<{
    ok: boolean;
    text: string;
  } | null>(null);

  function buildDraftGrader(): EvalCaseGraderDef {
    const label = name.trim() || `${rule}_${value.length + 1}`;
    const raw = exprOrValue.trim();
    if (rule === "cel_assertion") {
      return { type: "rule", name: label, rule, params: { expr: raw } };
    }
    if (rule === "max_supersteps") {
      return {
        type: "rule",
        name: label,
        rule,
        params: { max_supersteps: Number(raw) || 10 },
      };
    }
    if (rule === "max_cost_usd") {
      return {
        type: "rule",
        name: label,
        rule,
        params: { max_cost_usd: raw || "1.0" },
      };
    }
    if (rule === "node_order") {
      return {
        type: "rule",
        name: label,
        rule,
        params: {
          sequence: raw
            .split(",")
            .map((s) => s.trim())
            .filter(Boolean),
        },
      };
    }
    if (rule === "subgraph_visited") {
      return {
        type: "rule",
        name: label,
        rule,
        params: {
          graph_slugs: raw
            .split(",")
            .map((s) => s.trim())
            .filter(Boolean),
        },
      };
    }
    if (rule === "interrupt_assertion") {
      return {
        type: "rule",
        name: label,
        rule,
        params: {
          expected_types: raw
            .split(",")
            .map((s) => s.trim())
            .filter(Boolean),
        },
      };
    }
    return {
      type: "rule",
      name: label,
      rule,
      params: {
        nodes: raw
          .split(",")
          .map((s) => s.trim())
          .filter(Boolean),
      },
    };
  }

  async function handleValidateAndAdd() {
    const draft = buildDraftGrader();
    setValidationMsg(null);
    const res = await validateEvalAssertions([draft]);
    if (!res.valid) {
      setValidationMsg({ ok: false, text: res.errors.join("; ") });
      return;
    }
    onChange([...value, draft]);
    setName("");
    setExprOrValue("");
    setValidationMsg({ ok: true, text: `断言 "${draft.name}" 校验通过并已添加` });
  }

  return (
    <div className="flex flex-col gap-2 rounded-lg border border-border-subtle p-3">
      <div className="text-xs font-semibold text-text-primary">
        图轨迹断言构建器
      </div>
      <div className="grid grid-cols-3 gap-2">
        <Select onValueChange={setRule} value={rule}>
          <SelectTrigger aria-label="断言类型">
            <SelectValue />
          </SelectTrigger>
          <SelectContent>
            {RULE_OPTIONS.map((opt) => (
              <SelectItem key={opt} value={opt}>
                {opt}
              </SelectItem>
            ))}
          </SelectContent>
        </Select>
        <Input
          onChange={(e) => setName(e.target.value)}
          placeholder="断言名称"
          value={name}
        />
        <Button onClick={handleValidateAndAdd} variant="secondary">
          校验并添加
        </Button>
      </div>
      <Textarea
        onChange={(e) => setExprOrValue(e.target.value)}
        placeholder={
          rule === "cel_assertion"
            ? "例：trajectory.supersteps <= 6 && !('fallback' in trajectory.visited_nodes)"
            : "输入节点/子图列表（逗号分隔）或数值阈值"
        }
        rows={2}
        value={exprOrValue}
      />
      {validationMsg ? (
        <InlineAlert variant={validationMsg.ok ? "success" : "danger"}>
          {validationMsg.text}
        </InlineAlert>
      ) : null}
      {value.length > 0 ? (
        <div className="flex flex-wrap gap-1.5">
          {value.map((g, idx) => (
            <Badge key={`${g.name}-${idx}`} variant="neutral">
              {g.name} ({g.rule ?? g.type})
              <button
                className="ml-1 text-text-secondary hover:text-text-primary"
                onClick={() => onChange(value.filter((_, i) => i !== idx))}
                type="button"
              >
                ×
              </button>
            </Badge>
          ))}
        </div>
      ) : null}
    </div>
  );
}
