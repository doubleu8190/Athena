import { useQuery } from "@tanstack/react-query";
import { createParser } from "eventsource-parser";
import { useEffect, useState } from "react";

import {
  fetchStudioCatalog,
  fetchStudioCheckpointDiff,
  fetchStudioGraphDetail,
  fetchStudioTraceSnapshot,
  listStudioGraphs,
  listStudioRuns,
} from "./api";
import type { LiveNodeStatus, StudioTraceEvent } from "./types";

export const studioQueryKeys = {
  catalog: ["studio", "catalog"] as const,
  graphs: (kind?: string, keyword?: string) =>
    ["studio", "graphs", kind ?? "", keyword ?? ""] as const,
  detail: (graphId: string, versionId?: string | null) =>
    ["studio", "graph", graphId, versionId ?? ""] as const,
  runs: (graphId?: string) => ["studio", "runs", graphId ?? ""] as const,
  traceSnapshot: (runId: string) => ["studio", "trace", runId] as const,
  diff: (checkpointId: string, ns: string, compareTo?: string | null) =>
    ["studio", "diff", checkpointId, ns, compareTo ?? ""] as const,
};

export function useStudioCatalog() {
  return useQuery({
    queryKey: studioQueryKeys.catalog,
    queryFn: fetchStudioCatalog,
    staleTime: 60_000,
  });
}

export function useStudioGraphs(kind?: string, keyword?: string) {
  return useQuery({
    queryKey: studioQueryKeys.graphs(kind, keyword),
    queryFn: () => listStudioGraphs({ kind, keyword, limit: 100 }),
  });
}

export function useStudioGraphDetail(
  graphId: string | undefined,
  versionId?: string | null,
) {
  return useQuery({
    queryKey: studioQueryKeys.detail(graphId ?? "", versionId),
    queryFn: () => fetchStudioGraphDetail(graphId ?? "", versionId),
    enabled: Boolean(graphId),
  });
}

export function useStudioRuns(graphId?: string) {
  return useQuery({
    queryKey: studioQueryKeys.runs(graphId),
    queryFn: () => listStudioRuns({ graph_id: graphId, limit: 40 }),
    enabled: Boolean(graphId),
  });
}

export function useStudioTraceSnapshot(runId: string | null) {
  return useQuery({
    queryKey: studioQueryKeys.traceSnapshot(runId ?? ""),
    queryFn: () => fetchStudioTraceSnapshot(runId ?? ""),
    enabled: Boolean(runId),
  });
}

export function useStudioCheckpointDiff(
  checkpointId: string | null,
  checkpointNs = "",
  compareTo?: string | null,
) {
  return useQuery({
    queryKey: studioQueryKeys.diff(checkpointId ?? "", checkpointNs, compareTo),
    queryFn: () =>
      fetchStudioCheckpointDiff(checkpointId ?? "", checkpointNs, compareTo),
    enabled: Boolean(checkpointId),
  });
}

export interface RunTraceStreamState {
  events: StudioTraceEvent[];
  nodeStatuses: Record<string, LiveNodeStatus>;
  connected: boolean;
  error: string | null;
}

export function applyTraceEventToStatus(
  prev: Record<string, LiveNodeStatus>,
  evt: StudioTraceEvent,
): Record<string, LiveNodeStatus> {
  if (!evt.node_id) {
    return prev;
  }
  const next = { ...prev };
  if (evt.event === "node_started" || evt.event === "subgraph_entered") {
    next[evt.node_id] = "RUNNING";
  } else if (
    evt.event === "node_completed" ||
    evt.event === "subgraph_exited" ||
    evt.event === "route_evaluated" ||
    evt.event === "compaction_applied"
  ) {
    next[evt.node_id] = "SUCCEEDED";
  } else if (evt.event === "interrupt_raised") {
    next[evt.node_id] = "INTERRUPTED";
  } else if (evt.event === "node_failed") {
    next[evt.node_id] = "FAILED";
  }
  return next;
}

export function useRunTraceStream(runId: string | null): RunTraceStreamState {
  const [events, setEvents] = useState<StudioTraceEvent[]>([]);
  const [nodeStatuses, setNodeStatuses] = useState<
    Record<string, LiveNodeStatus>
  >({});
  const [connected, setConnected] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!runId) {
      setEvents([]);
      setNodeStatuses({});
      setConnected(false);
      setError(null);
      return;
    }
    const controller = new AbortController();
    let active = true;

    async function connect() {
      try {
        setError(null);
        const res = await fetch(
          `/api/v1/runs/${encodeURIComponent(runId ?? "")}/stream?modes=trace,updates,messages,custom`,
          {
            credentials: "same-origin",
            headers: { Accept: "text/event-stream" },
            signal: controller.signal,
          },
        );
        if (!res.ok || !res.body) {
          if (active) setError(`SSE 连接失败 (${res.status})`);
          return;
        }
        if (active) setConnected(true);
        const parser = createParser({
          onEvent(message) {
            if (!active) return;
            try {
              const parsed = JSON.parse(message.data) as Partial<StudioTraceEvent>;
              const evt: StudioTraceEvent = {
                mode: String(parsed.mode ?? "trace"),
                event: String(parsed.event ?? message.event ?? ""),
                checkpoint_ns: String(parsed.checkpoint_ns ?? ""),
                superstep: Number(parsed.superstep ?? 0),
                node_id: parsed.node_id ?? null,
                seq: Number(parsed.seq ?? 0),
                payload: (parsed.payload as Record<string, unknown>) ?? {},
              };
              setEvents((prev) => [...prev.slice(-199), evt]);
              setNodeStatuses((prev) => applyTraceEventToStatus(prev, evt));
            } catch {
              // 忽略非 JSON 心跳帧。
            }
          },
        });
        const reader = res.body.getReader();
        const decoder = new TextDecoder();
        while (active) {
          const { done, value } = await reader.read();
          if (done) break;
          parser.feed(decoder.decode(value, { stream: true }));
        }
      } catch (err) {
        if (active && !(err instanceof DOMException && err.name === "AbortError")) {
          setError(err instanceof Error ? err.message : "SSE 订阅中断");
        }
      } finally {
        if (active) setConnected(false);
      }
    }

    void connect();
    return () => {
      active = false;
      controller.abort();
    };
  }, [runId]);

  return { events, nodeStatuses, connected, error };
}
