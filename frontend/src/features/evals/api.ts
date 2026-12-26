import { apiJson } from "../../shared/api/client";
import type {
  EvalAssertionValidateResponse,
  EvalBranchDiffResponse,
  EvalCase,
  EvalCaseCreateInput,
  EvalCaseGraderDef,
  EvalCaseListResponse,
  EvalCheckpointPreviewResponse,
  EvalCheckpointSnapshotResponse,
  EvalDataset,
  EvalDatasetCreateInput,
  EvalDatasetListResponse,
  EvalDatasetVersion,
  EvalExperiment,
  EvalExperimentListResponse,
  EvalExperimentReportResponse,
  EvalForkReplayInput,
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

export function previewCheckpointSnapshot(input: {
  thread_id: string;
  checkpoint_id: string;
  checkpoint_ns?: string;
  apply_redaction?: boolean;
}): Promise<EvalCheckpointPreviewResponse> {
  return apiJson("/admin/evals/checkpoints/preview", {
    method: "POST",
    body: input,
  });
}

export function createCheckpointSnapshot(input: {
  thread_id: string;
  checkpoint_id: string;
  checkpoint_ns?: string;
  apply_redaction?: boolean;
  dataset_id?: string;
  case_key?: string;
  title?: string;
  graders?: EvalCaseGraderDef[];
}): Promise<EvalCheckpointSnapshotResponse> {
  return apiJson("/admin/evals/checkpoints/snapshots", {
    method: "POST",
    body: input,
  });
}

export function listEvalExperiments(
  page = 1,
  pageSize = 20,
): Promise<EvalExperimentListResponse> {
  return apiJson(`/admin/evals/experiments?page=${page}&page_size=${pageSize}`);
}

export function createForkReplayExperiment(
  input: EvalForkReplayInput,
): Promise<EvalExperiment> {
  return apiJson("/admin/evals/fork-replay", {
    method: "POST",
    body: input,
  });
}

export function getEvalExperimentReport(
  experimentId: string,
): Promise<EvalExperimentReportResponse> {
  return apiJson(
    `/admin/evals/experiments/${encodeURIComponent(experimentId)}/report`,
  );
}

export function getEvalCaseBranchDiff(
  experimentId: string,
  caseKey: string,
  treatmentVariantKey?: string,
): Promise<EvalBranchDiffResponse> {
  const qs = treatmentVariantKey
    ? `?treatment=${encodeURIComponent(treatmentVariantKey)}`
    : "";
  return apiJson(
    `/admin/evals/experiments/${encodeURIComponent(experimentId)}/cases/${encodeURIComponent(caseKey)}/diff${qs}`,
  );
}

export function cancelEvalExperiment(
  experimentId: string,
): Promise<EvalExperiment> {
  return apiJson(
    `/admin/evals/experiments/${encodeURIComponent(experimentId)}/cancel`,
    { method: "POST" },
  );
}

export function validateEvalAssertions(
  graders: EvalCaseGraderDef[],
): Promise<EvalAssertionValidateResponse> {
  return apiJson("/admin/evals/assertions/validate", {
    method: "POST",
    body: { graders },
  });
}

export function createDatasetExperiment(input: {
  name: string;
  description?: string;
  dataset_id: string;
  dataset_version_id: string;
  variants: {
    variant_key: string;
    label: string;
    is_control: boolean;
    execution_overrides: Record<string, unknown>;
  }[];
  trials_per_case?: number;
}): Promise<EvalExperiment> {
  return apiJson("/admin/evals/experiments", {
    method: "POST",
    body: input,
  });
}

export function runPairwiseJudge(
  experimentId: string,
  caseKey: string,
  input: {
    treatment_variant_key?: string;
    judge_model_profile_id?: string;
    rubric?: string;
  },
): Promise<{
  experiment_id: string;
  case_key: string;
  control_variant_key: string;
  treatment_variant_key: string;
  winner: string;
  reasoning: string;
  swapped: boolean;
}> {
  return apiJson(
    `/admin/evals/experiments/${encodeURIComponent(experimentId)}/cases/${encodeURIComponent(caseKey)}/pairwise`,
    {
      method: "POST",
      body: input,
    },
  );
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
