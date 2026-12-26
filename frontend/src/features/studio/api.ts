import { apiJson } from "../../shared/api/client";
import type {
  GraphSpec,
  StudioArtifactResponse,
  StudioCatalogResponse,
  StudioCheckpointDiffResponse,
  StudioGraphDetailResponse,
  StudioGraphListResponse,
  StudioPublishResponse,
  StudioRunSummary,
  StudioSaveDraftResponse,
  StudioTestRunResponse,
  StudioTraceSnapshotResponse,
  StudioValidateResponse,
} from "./types";

export function fetchStudioCatalog(): Promise<StudioCatalogResponse> {
  return apiJson<StudioCatalogResponse>("/admin/studio/catalog");
}

export function listStudioGraphs(params?: {
  kind?: string;
  keyword?: string;
  limit?: number;
  offset?: number;
}): Promise<StudioGraphListResponse> {
  const qs = new URLSearchParams();
  if (params?.kind) qs.set("kind", params.kind);
  if (params?.keyword) qs.set("keyword", params.keyword);
  if (params?.limit != null) qs.set("limit", String(params.limit));
  if (params?.offset != null) qs.set("offset", String(params.offset));
  const suffix = qs.toString() ? `?${qs.toString()}` : "";
  return apiJson<StudioGraphListResponse>(`/admin/studio/graphs${suffix}`);
}

export function createStudioGraph(body: {
  slug: string;
  name: string;
  description?: string;
  spec?: GraphSpec;
}): Promise<StudioGraphDetailResponse> {
  return apiJson<StudioGraphDetailResponse>("/admin/studio/graphs", {
    method: "POST",
    body,
  });
}

export function fetchStudioGraphDetail(
  graphId: string,
  versionId?: string | null,
): Promise<StudioGraphDetailResponse> {
  const suffix = versionId ? `?version_id=${encodeURIComponent(versionId)}` : "";
  return apiJson<StudioGraphDetailResponse>(
    `/admin/studio/graphs/${encodeURIComponent(graphId)}${suffix}`,
  );
}

export function saveStudioDraft(
  graphId: string,
  body: {
    spec: GraphSpec;
    ui_layout?: Record<string, unknown>;
    change_summary?: string;
  },
): Promise<StudioSaveDraftResponse> {
  return apiJson<StudioSaveDraftResponse>(
    `/admin/studio/graphs/${encodeURIComponent(graphId)}/draft`,
    { method: "PUT", body },
  );
}

export function validateStudioSpec(
  graphId: string,
  spec: GraphSpec,
): Promise<StudioValidateResponse> {
  return apiJson<StudioValidateResponse>(
    `/admin/studio/graphs/${encodeURIComponent(graphId)}/validate`,
    { method: "POST", body: { spec } },
  );
}

export function publishStudioDraft(
  graphId: string,
  changeSummary?: string,
): Promise<StudioPublishResponse> {
  return apiJson<StudioPublishResponse>(
    `/admin/studio/graphs/${encodeURIComponent(graphId)}/publish`,
    { method: "POST", body: { change_summary: changeSummary ?? "" } },
  );
}

export function activateStudioVersion(
  graphId: string,
  versionId: string,
): Promise<{ graph_id: string; active_version_id: string }> {
  return apiJson(
    `/admin/studio/graphs/${encodeURIComponent(graphId)}/versions/${encodeURIComponent(versionId)}/activate`,
    { method: "POST" },
  );
}

export function createStudioTestRun(
  graphId: string,
  body: {
    version_id?: string;
    model_profile_id?: string;
    input?: Record<string, unknown>;
  },
): Promise<StudioTestRunResponse> {
  return apiJson<StudioTestRunResponse>(
    `/admin/studio/graphs/${encodeURIComponent(graphId)}/test-run`,
    { method: "POST", body },
  );
}

export function listStudioRuns(params?: {
  graph_id?: string;
  graph_version_id?: string;
  status?: string;
  thread_id?: string;
  limit?: number;
  offset?: number;
}): Promise<{ items: StudioRunSummary[]; limit: number; offset: number }> {
  const qs = new URLSearchParams();
  if (params?.graph_id) qs.set("graph_id", params.graph_id);
  if (params?.graph_version_id)
    qs.set("graph_version_id", params.graph_version_id);
  if (params?.status) qs.set("status", params.status);
  if (params?.thread_id) qs.set("thread_id", params.thread_id);
  if (params?.limit != null) qs.set("limit", String(params.limit));
  if (params?.offset != null) qs.set("offset", String(params.offset));
  const suffix = qs.toString() ? `?${qs.toString()}` : "";
  return apiJson(`/admin/studio/runs${suffix}`);
}

export function fetchStudioTraceSnapshot(
  runId: string,
): Promise<StudioTraceSnapshotResponse> {
  return apiJson<StudioTraceSnapshotResponse>(
    `/admin/studio/runs/${encodeURIComponent(runId)}/trace-snapshot`,
  );
}

export function fetchStudioCheckpointDiff(
  checkpointId: string,
  checkpointNs = "",
  compareTo?: string | null,
): Promise<StudioCheckpointDiffResponse> {
  const qs = new URLSearchParams({ checkpoint_ns: checkpointNs });
  if (compareTo) qs.set("compare_to", compareTo);
  return apiJson<StudioCheckpointDiffResponse>(
    `/admin/studio/checkpoints/${encodeURIComponent(checkpointId)}/diff?${qs.toString()}`,
  );
}

export function fetchStudioArtifact(
  artifactId: string,
): Promise<StudioArtifactResponse> {
  return apiJson<StudioArtifactResponse>(
    `/admin/studio/artifacts/${encodeURIComponent(artifactId)}`,
  );
}

export function fetchStudioVersionSpec(versionId: string): Promise<{
  version_id: string;
  graph_id: string;
  version_no: number;
  status: string | null;
  spec: GraphSpec;
  ui_layout: Record<string, unknown>;
}> {
  return apiJson(`/admin/studio/versions/${encodeURIComponent(versionId)}`);
}

export function forkStudioThread(
  threadId: string,
  body: {
    target_checkpoint_id: string;
    checkpoint_ns?: string;
    source_branch_id?: string;
    branch_name?: string;
    state_patch?: Record<string, unknown>;
    override_model_profile_id?: string;
    override_prompt_version_id?: string;
    override_graph_version_id?: string;
    resume_immediately?: boolean;
  },
): Promise<{
  thread_id: string;
  branch_id: string;
  run_id: string | null;
  head_checkpoint_id: string | null;
}> {
  return apiJson(
    `/admin/studio/threads/${encodeURIComponent(threadId)}/fork`,
    { method: "POST", body },
  );
}
