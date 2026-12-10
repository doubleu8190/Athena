import { apiJson } from "../../shared/api/client";
import type {
  EvalCase,
  EvalCaseCreateInput,
  EvalCaseListResponse,
  EvalDataset,
  EvalDatasetCreateInput,
  EvalDatasetListResponse,
  EvalDatasetVersion,
  EvalRun,
  EvalRunCreateInput,
  EvalRunComparison,
  EvalRunListResponse,
  EvalTrialDetailResponse,
  EvalTrialListResponse,
} from "./model";

export function listEvalDatasets(
  page = 1,
  pageSize = 20,
): Promise<EvalDatasetListResponse> {
  return apiJson(`/admin/evals/datasets?page=${page}&page_size=${pageSize}`);
}

export function createEvalDataset(
  input: EvalDatasetCreateInput,
): Promise<EvalDataset> {
  return apiJson("/admin/evals/datasets", {
    method: "POST",
    body: input,
  });
}

export function deleteEvalDataset(datasetId: string): Promise<void> {
  return apiJson(`/admin/evals/datasets/${encodeURIComponent(datasetId)}`, {
    method: "DELETE",
  });
}

export function publishEvalDatasetVersion(
  datasetId: string,
  changelog?: string,
): Promise<EvalDatasetVersion> {
  return apiJson(
    `/admin/evals/datasets/${encodeURIComponent(datasetId)}/publish`,
    {
      method: "POST",
      body: changelog ? { changelog } : {},
    },
  );
}

export function listEvalCases(datasetId: string): Promise<EvalCaseListResponse> {
  return apiJson(
    `/admin/evals/datasets/${encodeURIComponent(datasetId)}/cases`,
  );
}

export function createEvalCase(
  datasetId: string,
  input: EvalCaseCreateInput,
): Promise<EvalCase> {
  return apiJson(
    `/admin/evals/datasets/${encodeURIComponent(datasetId)}/cases`,
    {
      method: "POST",
      body: input,
    },
  );
}

export function deleteEvalCase(caseId: string): Promise<void> {
  return apiJson(`/admin/evals/cases/${encodeURIComponent(caseId)}`, {
    method: "DELETE",
  });
}

export function listEvalRuns(
  datasetId?: string,
  page = 1,
  pageSize = 20,
): Promise<EvalRunListResponse> {
  const params = new URLSearchParams({
    page: String(page),
    page_size: String(pageSize),
  });
  if (datasetId) {
    params.set("dataset_id", datasetId);
  }
  return apiJson(`/admin/evals/runs?${params.toString()}`);
}

export function createEvalRun(input: EvalRunCreateInput): Promise<EvalRun> {
  return apiJson("/admin/evals/runs", {
    method: "POST",
    body: input,
  });
}

export function cancelEvalRun(runId: string): Promise<EvalRun> {
  return apiJson(`/admin/evals/runs/${encodeURIComponent(runId)}/cancel`, {
    method: "POST",
  });
}

export function listEvalTrials(
  runId: string,
  page = 1,
  pageSize = 50,
): Promise<EvalTrialListResponse> {
  return apiJson(
    `/admin/evals/runs/${encodeURIComponent(runId)}/trials?page=${page}&page_size=${pageSize}`,
  );
}

export function getEvalTrialDetail(
  trialId: string,
): Promise<EvalTrialDetailResponse> {
  return apiJson(`/admin/evals/trials/${encodeURIComponent(trialId)}`);
}

export function setEvalBaseline(runId: string, enabled: boolean): Promise<EvalRun> {
  return apiJson(`/admin/evals/runs/${encodeURIComponent(runId)}/baseline`, {
    method: "POST",
    body: { enabled },
  });
}

export function compareEvalRuns(runId: string, baselineId: string): Promise<EvalRunComparison> {
  return apiJson(`/admin/evals/runs/${encodeURIComponent(runId)}/diff?baseline=${encodeURIComponent(baselineId)}`);
}
