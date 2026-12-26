import { AlertCircle, AlertTriangle, CheckCircle2 } from "lucide-react";

import type { GraphDiagnostic } from "../types";

export interface DiagnosticsDrawerProps {
  diagnostics: GraphDiagnostic[];
  onSelectNode?: (nodeId: string) => void;
}

export function DiagnosticsDrawer({
  diagnostics,
  onSelectNode,
}: DiagnosticsDrawerProps) {
  if (diagnostics.length === 0) {
    return (
      <div className="flex items-center gap-2 rounded-xl border border-emerald-200 bg-emerald-50/70 px-3 py-2 text-xs text-emerald-700">
        <CheckCircle2 className="h-4 w-4" />
        <span>静态编译校验通过，无错误或警告</span>
      </div>
    );
  }

  return (
    <div className="max-h-[160px] overflow-y-auto rounded-xl border border-border-subtle bg-canvas">
      <div className="border-b border-border-subtle px-3 py-1.5 text-xs font-semibold text-text-primary">
        编译诊断 ({diagnostics.length})
      </div>
      <div className="divide-y divide-border-subtle">
        {diagnostics.map((d, i) => {
          const isError = d.severity === "ERROR";
          return (
            <button
              className="flex w-full items-start gap-2 px-3 py-2 text-left text-xs transition hover:bg-surface-subtle/60"
              key={`${d.code}-${d.node_id}-${i}`}
              onClick={() => {
                if (d.node_id && onSelectNode) onSelectNode(d.node_id);
              }}
              type="button"
            >
              {isError ? (
                <AlertCircle className="mt-0.5 h-3.5 w-3.5 shrink-0 text-red-500" />
              ) : (
                <AlertTriangle className="mt-0.5 h-3.5 w-3.5 shrink-0 text-amber-500" />
              )}
              <div className="min-w-0 flex-1">
                <span className="font-mono text-[10px] text-text-secondary">
                  [{d.code}]
                </span>{" "}
                <span className="text-text-primary">{d.message}</span>
                {d.node_id && (
                  <span className="ml-2 rounded bg-surface-subtle px-1.5 py-0.5 text-[10px] text-text-secondary">
                    节点: {d.node_id}
                  </span>
                )}
              </div>
            </button>
          );
        })}
      </div>
    </div>
  );
}
