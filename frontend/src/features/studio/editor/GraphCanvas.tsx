import dagre from "@dagrejs/dagre";
import {
  Background,
  Controls,
  Handle,
  MiniMap,
  Position,
  ReactFlow,
  type Connection,
  type Edge,
  type Node,
  type NodeProps,
} from "@xyflow/react";
import "@xyflow/react/dist/style.css";
import { AlertCircle, LayoutGrid } from "lucide-react";
import { useMemo } from "react";

import { Button } from "../../../shared/ui/Button";
import type {
  GraphDiagnostic,
  GraphSpec,
  LiveNodeStatus,
} from "../types";

export const END_NODE_ID = "__END__";

export interface DerivedTopologyEdge {
  id: string;
  from: string;
  to: string;
  label?: string;
  kind: "STATIC" | "CONDITIONAL" | "ROUTE" | "ROUTE_DEFAULT" | "REJECT";
}

export interface CanvasTopology {
  nodeIds: string[];
  hasEndNode: boolean;
  edges: DerivedTopologyEdge[];
}

export function buildCanvasTopology(spec: GraphSpec): CanvasTopology {
  const nodeIds = spec.nodes.map((n) => n.id);
  const edges: DerivedTopologyEdge[] = [];
  let hasEndNode = false;

  const pushEdge = (edge: DerivedTopologyEdge) => {
    if (!edge.from || !edge.to) return;
    if (edge.to === END_NODE_ID) {
      hasEndNode = true;
    }
    edges.push(edge);
  };

  spec.edges.forEach((e, idx) => {
    pushEdge({
      id: e.id || `e_${idx}`,
      from: e.from,
      to: e.to,
      label: e.label || (e.kind === "CONDITIONAL" ? "条件" : undefined),
      kind: e.kind === "CONDITIONAL" ? "CONDITIONAL" : "STATIC",
    });
  });

  for (const node of spec.nodes) {
    const config = node.config ?? {};
    if (node.type === "branch_router_node") {
      const cases = Array.isArray(config.cases) ? config.cases : [];
      cases.forEach((rawCase, idx) => {
        if (!rawCase || typeof rawCase !== "object") return;
        const item = rawCase as Record<string, unknown>;
        const target = typeof item.target === "string" ? item.target : "";
        const caseId = typeof item.id === "string" ? item.id : `case_${idx + 1}`;
        pushEdge({
          id: `route_${node.id}_${caseId}_${idx}`,
          from: node.id,
          to: target,
          label: caseId,
          kind: "ROUTE",
        });
      });
      if (typeof config.default_target === "string" && config.default_target) {
        pushEdge({
          id: `route_${node.id}_default`,
          from: node.id,
          to: config.default_target,
          label: "默认",
          kind: "ROUTE_DEFAULT",
        });
      }
    }

    if (
      node.type === "human_task_node" &&
      typeof config.on_reject_target === "string" &&
      config.on_reject_target
    ) {
      pushEdge({
        id: `reject_${node.id}_${config.on_reject_target}`,
        from: node.id,
        to: config.on_reject_target,
        label: "驳回打回",
        kind: "REJECT",
      });
    }
  }

  return {
    nodeIds: hasEndNode ? [...nodeIds, END_NODE_ID] : nodeIds,
    hasEndNode,
    edges,
  };
}

interface StudioNodeData extends Record<string, unknown> {
  label: string;
  nodeType: string;
  isEntry: boolean;
  isEnd?: boolean;
  errorCount: number;
  liveStatus?: LiveNodeStatus;
}

const STATUS_BORDER: Record<LiveNodeStatus, string> = {
  PENDING: "border-border-subtle",
  RUNNING: "border-blue-500 ring-2 ring-blue-500/30",
  SUCCEEDED: "border-emerald-500",
  INTERRUPTED: "border-amber-500",
  FAILED: "border-red-500",
};

function StudioNodeCard({ data, selected }: NodeProps<Node<StudioNodeData>>) {
  if (data.isEnd) {
    return (
      <div className="flex min-w-[96px] items-center justify-center rounded-full border border-border-subtle bg-surface-subtle px-3 py-1.5 text-[11px] font-semibold tracking-wide text-text-secondary shadow-xs">
        <Handle position={Position.Top} type="target" />
        END
      </div>
    );
  }

  const borderClass = data.liveStatus
    ? STATUS_BORDER[data.liveStatus]
    : data.errorCount > 0
      ? "border-red-500"
      : selected
        ? "border-brand ring-2 ring-brand/20"
        : "border-border-subtle";

  return (
    <div
      className={`min-w-[168px] rounded-xl border bg-canvas px-3 py-2.5 shadow-xs transition ${borderClass}`}
    >
      <Handle position={Position.Top} type="target" />
      <div className="flex items-start justify-between gap-2">
        <div className="min-w-0">
          <div className="truncate text-xs font-semibold text-text-primary">
            {data.label}
          </div>
          <div className="mt-0.5 truncate text-[10px] text-text-secondary">
            {data.nodeType}
          </div>
        </div>
        {data.errorCount > 0 && (
          <span
            className="inline-flex shrink-0 items-center gap-0.5 rounded-full bg-red-500/10 px-1.5 py-0.5 text-[10px] font-medium text-red-600"
            title={`${data.errorCount} 个校验错误`}
          >
            <AlertCircle className="h-3 w-3" />
            {data.errorCount}
          </span>
        )}
      </div>
      <div className="mt-1.5 flex flex-wrap items-center gap-1">
        {data.isEntry && (
          <span className="rounded bg-brand/10 px-1.5 py-0.5 text-[10px] font-medium text-brand">
            ENTRY
          </span>
        )}
        {data.liveStatus && (
          <span className="rounded bg-surface-subtle px-1.5 py-0.5 text-[10px] text-text-secondary">
            {data.liveStatus}
          </span>
        )}
      </div>
      <Handle position={Position.Bottom} type="source" />
    </div>
  );
}

const nodeTypes = { studioNode: StudioNodeCard };

function computeAutoLayout(
  spec: GraphSpec,
  topology: CanvasTopology,
): Record<string, { x: number; y: number }> {
  const g = new dagre.graphlib.Graph();
  g.setDefaultEdgeLabel(() => ({}));
  g.setGraph({ rankdir: "TB", nodesep: 60, ranksep: 72 });
  for (const node of spec.nodes) {
    g.setNode(node.id, { width: 180, height: 76 });
  }
  if (topology.hasEndNode) {
    g.setNode(END_NODE_ID, { width: 100, height: 36 });
  }
  for (const edge of topology.edges) {
    if (edge.from && edge.to) {
      g.setEdge(edge.from, edge.to);
    }
  }
  dagre.layout(g);
  const coords: Record<string, { x: number; y: number }> = {};
  for (const node of spec.nodes) {
    const pos = g.node(node.id);
    if (pos) {
      coords[node.id] = { x: Math.round(pos.x - 90), y: Math.round(pos.y - 38) };
    }
  }
  if (topology.hasEndNode) {
    const endPos = g.node(END_NODE_ID);
    if (endPos) {
      coords[END_NODE_ID] = {
        x: Math.round(endPos.x - 50),
        y: Math.round(endPos.y - 18),
      };
    }
  }
  return coords;
}

export interface GraphCanvasProps {
  spec: GraphSpec;
  diagnostics?: GraphDiagnostic[];
  liveStatuses?: Record<string, LiveNodeStatus>;
  selectedNodeId?: string | null;
  readOnly?: boolean;
  compact?: boolean;
  onSelectNode?: (nodeId: string | null) => void;
  onConnectEdge?: (connection: Connection) => void;
  onUpdateLayout?: (positions: Record<string, { x: number; y: number }>) => void;
}

export function GraphCanvas({
  spec,
  diagnostics = [],
  liveStatuses,
  selectedNodeId,
  readOnly = false,
  compact = false,
  onSelectNode,
  onConnectEdge,
  onUpdateLayout,
}: GraphCanvasProps) {
  const topology = useMemo(() => buildCanvasTopology(spec), [spec]);

  const layoutNodes = useMemo(() => {
    const stored = (spec.ui_layout?.nodes ?? {}) as Record<
      string,
      { x: number; y: number }
    >;
    const hasAll = topology.nodeIds.every((id) => stored[id] != null);
    return hasAll ? stored : computeAutoLayout(spec, topology);
  }, [spec, topology]);

  const nodes: Node<StudioNodeData>[] = useMemo(() => {
    const errorCounts: Record<string, number> = {};
    for (const d of diagnostics) {
      if (d.severity === "ERROR" && d.node_id) {
        errorCounts[d.node_id] = (errorCounts[d.node_id] ?? 0) + 1;
      }
    }
    const baseNodes: Node<StudioNodeData>[] = spec.nodes.map((node) => ({
      id: node.id,
      type: "studioNode",
      selected: node.id === selectedNodeId,
      position: layoutNodes[node.id] ?? { x: 80, y: 80 },
      data: {
        label: node.label || node.id,
        nodeType: node.type,
        isEntry: spec.entry_node === node.id,
        errorCount: errorCounts[node.id] ?? 0,
        liveStatus: liveStatuses?.[node.id],
      },
    }));
    if (topology.hasEndNode) {
      baseNodes.push({
        id: END_NODE_ID,
        type: "studioNode",
        selected: false,
        selectable: false,
        draggable: false,
        position: layoutNodes[END_NODE_ID] ?? { x: 120, y: 320 },
        data: {
          label: "END",
          nodeType: "end",
          isEntry: false,
          isEnd: true,
          errorCount: 0,
        },
      });
    }
    return baseNodes;
  }, [spec, topology.hasEndNode, diagnostics, layoutNodes, liveStatuses, selectedNodeId]);

  const edges: Edge[] = useMemo(
    () =>
      topology.edges.map((e) => {
        const isDashed =
          e.kind === "ROUTE" ||
          e.kind === "ROUTE_DEFAULT" ||
          e.kind === "REJECT" ||
          e.kind === "CONDITIONAL";
        const stroke =
          e.kind === "REJECT"
            ? "#d97706"
            : e.kind === "ROUTE"
              ? "#0f766e"
              : undefined;
        return {
          id: e.id,
          source: e.from,
          target: e.to,
          label: e.label,
          animated: e.kind === "CONDITIONAL",
          style:
            isDashed || stroke
              ? {
                  ...(isDashed ? { strokeDasharray: "5 4" } : {}),
                  ...(stroke ? { stroke } : {}),
                }
              : undefined,
          labelStyle:
            e.kind === "REJECT"
              ? { fill: "#b45309", fontSize: 10, fontWeight: 500 }
              : { fontSize: 10 },
        };
      }),
    [topology.edges],
  );

  const minHeightClass = compact ? "min-h-[260px]" : "min-h-[420px]";

  return (
    <div
      className={`relative h-full w-full ${minHeightClass} rounded-xl border border-border-subtle bg-surface-subtle/30`}
    >
      {!readOnly && !compact && onUpdateLayout && (
        <div className="absolute right-3 top-3 z-10">
          <Button
            onClick={() => onUpdateLayout(computeAutoLayout(spec, topology))}
            size="sm"
            variant="secondary"
          >
            <LayoutGrid className="mr-1.5 h-3.5 w-3.5" />
            自动布局
          </Button>
        </div>
      )}
      <ReactFlow
        edges={edges}
        fitView
        nodes={nodes}
        nodesConnectable={!readOnly}
        nodesDraggable={!readOnly}
        nodeTypes={nodeTypes}
        onConnect={(conn) => {
          if (!readOnly && onConnectEdge) onConnectEdge(conn);
        }}
        onNodeClick={(_, node) => {
          if (node.id === END_NODE_ID) return;
          onSelectNode?.(node.id);
        }}
        onPaneClick={() => onSelectNode?.(null)}
      >
        <Background gap={16} size={1} />
        <Controls />
        {!compact && <MiniMap pannable zoomable />}
      </ReactFlow>
    </div>
  );
}
