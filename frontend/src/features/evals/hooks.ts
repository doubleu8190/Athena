import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";

import {
  cancelEvalRun,
  createEvalCase,
  createEvalDataset,
  createEvalRun,
  deleteEvalCase,
  deleteEvalDataset,
  getEvalCostReport,
  getEvalTrialDetail,
  importSessionAsCase,
  listEvalCases,
  listEvalDatasets,
  listEvalRuns,
  listEvalTrials,
  previewSessionImport,
  publishEvalDatasetVersion,
  submitHumanReview,
} from "./api";
import type {
  EvalCaseCreateInput,
  EvalDatasetCreateInput,
  EvalRunCreateInput,
  EvalTrialReviewFilter,
  HumanReviewInput,
  SessionImportInput,
} from "./model";

export const evalQueryKeys = {
  datasets: (page: number) => ["admin", "evals", "datasets", page] as const,
  cases: (datasetId: string | null) =>
    ["admin", "evals", "cases", datasetId] as const,
  runs: (datasetId?: string) =>
    ["admin", "evals", "runs", datasetId ?? "all"] as const,
  trials: (runId: string | null, filter: EvalTrialReviewFilter = "all") =>
    ["admin", "evals", "trials", runId, filter] as const,
  trialDetail: (trialId: string | null) =>
    ["admin", "evals", "trial-detail", trialId] as const,
  costReport: (days: number, datasetId?: string) =>
    ["admin", "evals", "cost-report", days, datasetId ?? "all"] as const,
};

export function useEvalDatasets(page = 1) {
  return useQuery({
    queryKey: evalQueryKeys.datasets(page),
    queryFn: () => listEvalDatasets(page),
  });
}

export function useEvalCases(datasetId: string | null) {
  return useQuery({
    queryKey: evalQueryKeys.cases(datasetId),
    queryFn: () => listEvalCases(datasetId!),
    enabled: Boolean(datasetId),
  });
}

export function useEvalRuns(datasetId?: string) {
  return useQuery({
    queryKey: evalQueryKeys.runs(datasetId),
    queryFn: () => listEvalRuns(datasetId),
    refetchInterval: (query) => {
      const items = query.state.data?.items ?? [];
      const hasActive = items.some(
        (r) => r.status === "queued" || r.status === "running",
      );
      return hasActive ? 3000 : false;
    },
  });
}

export function useEvalTrials(
  runId: string | null,
  filter: EvalTrialReviewFilter = "all",
) {
  return useQuery({
    queryKey: evalQueryKeys.trials(runId, filter),
    queryFn: () => {
      if (filter === "auto_failed") {
        return listEvalTrials(runId!, { autoPassed: false });
      }
      if (filter === "all") {
        return listEvalTrials(runId!);
      }
      return listEvalTrials(runId!, { reviewStatus: filter });
    },
    enabled: Boolean(runId),
  });
}

export function useEvalTrialDetail(trialId: string | null) {
  return useQuery({
    queryKey: evalQueryKeys.trialDetail(trialId),
    queryFn: () => getEvalTrialDetail(trialId!),
    enabled: Boolean(trialId),
  });
}

export function useEvalCostReport(days = 30, datasetId?: string) {
  return useQuery({
    queryKey: evalQueryKeys.costReport(days, datasetId),
    queryFn: () => getEvalCostReport(days, datasetId),
  });
}

export function useCreateEvalDatasetMutation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (input: EvalDatasetCreateInput) => createEvalDataset(input),
    onSuccess: () => {
      void qc.invalidateQueries({ queryKey: ["admin", "evals", "datasets"] });
    },
  });
}

export function useDeleteEvalDatasetMutation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (datasetId: string) => deleteEvalDataset(datasetId),
    onSuccess: () => {
      void qc.invalidateQueries({ queryKey: ["admin", "evals", "datasets"] });
    },
  });
}

export function usePublishEvalDatasetMutation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ datasetId, changelog }: { datasetId: string; changelog?: string }) =>
      publishEvalDatasetVersion(datasetId, changelog),
    onSuccess: () => {
      void qc.invalidateQueries({ queryKey: ["admin", "evals", "datasets"] });
    },
  });
}

export function useCreateEvalCaseMutation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ datasetId, input }: { datasetId: string; input: EvalCaseCreateInput }) =>
      createEvalCase(datasetId, input),
    onSuccess: (_data, vars) => {
      void qc.invalidateQueries({ queryKey: evalQueryKeys.cases(vars.datasetId) });
      void qc.invalidateQueries({ queryKey: ["admin", "evals", "datasets"] });
    },
  });
}

export function useDeleteEvalCaseMutation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (caseId: string) => deleteEvalCase(caseId),
    onSuccess: () => {
      void qc.invalidateQueries({ queryKey: ["admin", "evals", "cases"] });
      void qc.invalidateQueries({ queryKey: ["admin", "evals", "datasets"] });
    },
  });
}

export function useCreateEvalRunMutation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (input: EvalRunCreateInput) => createEvalRun(input),
    onSuccess: () => {
      void qc.invalidateQueries({ queryKey: ["admin", "evals", "runs"] });
      void qc.invalidateQueries({ queryKey: ["admin", "evals", "datasets"] });
    },
  });
}

export function useCancelEvalRunMutation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (runId: string) => cancelEvalRun(runId),
    onSuccess: () => {
      void qc.invalidateQueries({ queryKey: ["admin", "evals", "runs"] });
    },
  });
}

export function useSubmitHumanReviewMutation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ trialId, input }: { trialId: string; input: HumanReviewInput }) =>
      submitHumanReview(trialId, input),
    onSuccess: (_data, vars) => {
      void qc.invalidateQueries({ queryKey: evalQueryKeys.trialDetail(vars.trialId) });
      void qc.invalidateQueries({ queryKey: ["admin", "evals", "trials"] });
      void qc.invalidateQueries({ queryKey: ["admin", "evals", "runs"] });
    },
  });
}

export function usePreviewSessionImportMutation() {
  return useMutation({
    mutationFn: (sessionId: string) => previewSessionImport(sessionId),
  });
}

export function useImportSessionCaseMutation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ datasetId, input }: { datasetId: string; input: SessionImportInput }) =>
      importSessionAsCase(datasetId, input),
    onSuccess: (_data, vars) => {
      void qc.invalidateQueries({ queryKey: evalQueryKeys.cases(vars.datasetId) });
      void qc.invalidateQueries({ queryKey: ["admin", "evals", "datasets"] });
    },
  });
}
