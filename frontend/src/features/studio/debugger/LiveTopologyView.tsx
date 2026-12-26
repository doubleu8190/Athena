import { useEffect, useMemo, useState } from "react";

import { fetchStudioVersionSpec } from "../api";
import { GraphCanvas } from "../editor/GraphCanvas";
import type {
  GraphSpec,
  LiveNodeStatus,
  StudioCheckpointItem,
} from "../types";

export interface LiveTopologyViewProps {
  spec: GraphSpec;
  liveStatuses: Record<string, LiveNodeStatus>;
  checkpoints: StudioCheckpointItem[];
  connected: boolean;
  onSelectCheckpoint?: (ck: StudioCheckpointItem) => void;
}

export function LiveTopologyView({
  spec,
  liveStatuses,
  checkpoints,
  connected,
  onSelectCheckpoint,
}: LiveTopologyViewProps) {
  const [activeNamespace, setActiveNamespace] = useState<string>("");
  const [subgraphSpecs, setSubgraphSpecs] = useState<Record<string, GraphSpec>>(
    {},
  );
  const [loadingSubgraph, setLoadingSubgraph] = useState(false);

  const namespaces = Array.from(
    new Set(["", ...checkpoints.map((c) => c.checkpoint_ns || "")]),
  );

  const nsCheckpoints = useMemo(
    () => checkpoints.filter((c) => (c.checkpoint_ns || "") === activeNamespace),
    [checkpoints, activeNamespace],
  );

  const activeSubgraphVersionId = useMemo(() => {
    if (!activeNamespace) {
      return null;
    }
    const sample = nsCheckpoints[0];
    if (!sample) {
      return null;
    }
    const metaSubVer = sample.metadata?.subgraph_version_id;
    if (typeof metaSubVer === "string" && metaSubVer.trim()) {
      return metaSubVer.trim();
    }
    return sample.graph_version_id || null;
  }, [activeNamespace, nsCheckpoints]);

  useEffect(() => {
    if (
      !activeNamespace ||
      !activeSubgraphVersionId ||
      subgraphSpecs[activeSubgraphVersionId]
    ) {
      return;
    }
    let cancelled = false;
    setLoadingSubgraph(true);
    fetchStudioVersionSpec(activeSubgraphVersionId)
      .then((res) => {
        if (!cancelled && res.spec && Array.isArray(res.spec.nodes)) {
          setSubgraphSpecs((prev) => ({
            ...prev,
            [activeSubgraphVersionId]: res.spec,
          }));
        }
      })
      .catch(() => {
        // 子图无持久化版本快照时回退展示主图拓扑。
      })
      .finally(() => {
        if (!cancelled) {
          setLoadingSubgraph(false);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [activeNamespace, activeSubgraphVersionId, subgraphSpecs]);

  const activeSpec =
    activeNamespace &&
    activeSubgraphVersionId &&
    subgraphSpecs[activeSubgraphVersionId]
      ? subgraphSpecs[activeSubgraphVersionId]
      : spec;

  const filteredStatuses = useMemo(() => {
    if (!activeNamespace) {
      return liveStatuses;
    }
    const summary: Record<string, LiveNodeStatus> = {};
    for (const n of activeSpec.nodes) {
      if (liveStatuses[n.id]) {
        summary[n.id] = liveStatuses[n.id];
      } else if (activeSpec === spec && n.type === "subgraph_node") {
        summary[n.id] = "SUCCEEDED";
      }
    }
    return summary;
  }, [activeNamespace, activeSpec, liveStatuses, spec]);

  return (
    <div className="flex h-full flex-col gap-2">
      <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-border-subtle bg-canvas px-3 py-2 text-xs">
        <div className="flex items-center gap-2">
          <span
            className={`h-2 w-2 rounded-full ${connected ? "bg-emerald-500" : "bg-slate-400"}`}
          />
          <span className="text-text-secondary">
            {connected ? "SSE trace 实时连接中" : "已展示历史快照"}
          </span>
        </div>
        <div className="flex flex-wrap items-center gap-1">
          <span className="text-text-secondary">命名空间:</span>
          {namespaces.map((ns) => (
            <button
              className={`rounded-md px-2 py-0.5 font-mono text-[10px] transition ${
                activeNamespace === ns
                  ? "bg-brand text-white"
                  : "bg-surface-subtle text-text-secondary hover:text-text-primary"
              }`}
              key={ns || "__root__"}
              onClick={() => {
                setActiveNamespace(ns);
                const latest = checkpoints
                  .filter((c) => (c.checkpoint_ns || "") === ns)
                  .at(-1);
                if (latest && onSelectCheckpoint) {
                  onSelectCheckpoint(latest);
                }
              }}
              type="button"
            >
              {ns || "ROOT"}
            </button>
          ))}
        </div>
      </div>

      {activeNamespace && (
        <div className="flex items-center justify-between rounded-lg border border-border-subtle bg-surface-subtle/40 px-3 py-1.5 text-[11px] text-text-secondary">
          <span className="font-mono">
            子图命名空间: {activeNamespace}
            {activeSpec !== spec ? ` (${activeSpec.name || activeSpec.slug})` : ""}
          </span>
          <span>
            {loadingSubgraph ? "加载子图拓扑中..." : `${nsCheckpoints.length} 个快照`}
            {activeSubgraphVersionId
              ? ` · 版本 ${activeSubgraphVersionId.slice(0, 12)}`
              : ""}
          </span>
        </div>
      )}

      <div className="min-h-[380px] flex-1">
        <GraphCanvas liveStatuses={filteredStatuses} readOnly spec={activeSpec} />
      </div>
    </div>
  );
}
