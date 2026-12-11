import { apiDownload, apiJson, type DownloadedFile } from "../../shared/api/client";
import type {
  EvalCase,
  EvalCaseCreateInput,
  EvalCaseListResponse,
  EvalCostReportResponse,
  EvalDataset,
  EvalDatasetCreateInput,
  EvalDatasetListResponse,
  EvalDatasetVersion,
  EvalRun,
  EvalRunCreateInput,
  EvalRunListResponse,
  EvalTrialDetailResponse,
  EvalTrialListResponse,
  HumanReviewInput,
  SessionImportInput,
  SessionImportPreviewResponse,
  SessionImportResponse,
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

export interface ListEvalTrialsOptions {
  status?: string;
  reviewStatus?: string;
  autoPassed?: boolean;
  page?: number;
  pageSize?: number;
}

export function listEvalTrials(
  runId: string,
  options: ListEvalTrialsOptions = {},
): Promise<EvalTrialListResponse> {
  const params = new URLSearchParams({
    page: String(options.page ?? 1),
    page_size: String(options.pageSize ?? 50),
  });
  if (options.status) {
    params.set("status", options.status);
  }
  if (options.reviewStatus) {
    params.set("review_status", options.reviewStatus);
  }
  if (options.autoPassed !== undefined) {
    params.set("auto_passed", String(options.autoPassed));
  }
  return apiJson(
    `/admin/evals/runs/${encodeURIComponent(runId)}/trials?${params.toString()}`,
  );
}

export function getEvalTrialDetail(
  trialId: string,
): Promise<EvalTrialDetailResponse> {
  return apiJson(`/admin/evals/trials/${encodeURIComponent(trialId)}`);
}

export function submitHumanReview(
  trialId: string,
  input: HumanReviewInput,
): Promise<EvalTrialDetailResponse> {
  return apiJson(`/admin/evals/trials/${encodeURIComponent(trialId)}/human-review`, {
    method: "POST",
    body: input,
  });
}

export function previewSessionImport(
  sessionId: string,
): Promise<SessionImportPreviewResponse> {
  return apiJson("/admin/evals/sessions/preview", {
    method: "POST",
    body: { session_id: sessionId },
  });
}

export function importSessionAsCase(
  datasetId: string,
  input: SessionImportInput,
): Promise<SessionImportResponse> {
  return apiJson(
    `/admin/evals/datasets/${encodeURIComponent(datasetId)}/import-session`,
    {
      method: "POST",
      body: input,
    },
  );
}

export function getEvalCostReport(
  days = 30,
  datasetId?: string,
): Promise<EvalCostReportResponse> {
  const params = new URLSearchParams({ days: String(days) });
  if (datasetId) {
    params.set("dataset_id", datasetId);
  }
  return apiJson(`/admin/evals/reports/cost?${params.toString()}`);
}

export function downloadEvalRunReport(
  runId: string,
  format: "markdown" | "junit",
  gatePassRate?: number,
): Promise<DownloadedFile> {
  const params = new URLSearchParams({ format });
  if (gatePassRate !== undefined) {
    params.set("gate_pass_rate", String(gatePassRate));
  }
  return apiDownload(
    `/admin/evals/runs/${encodeURIComponent(runId)}/report?${params.toString()}`,
  );
}
