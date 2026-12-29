import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";

import {
  cancelEvalRun,
  createEvalCase,
  createEvalDataset,
  createEvalRun,
  deleteEvalCase,
  deleteEvalDataset,
  getEvalTrialDetail,
  importEvalSessionCase,
  listEvalCases,
  listEvalDatasets,
  listEvalRuns,
  listEvalTrials,
  previewEvalSessionImport,
  publishEvalDatasetVersion,
  submitEvalHumanReview,
} from "./api";
import type {
  EvalCaseCreateInput,
  EvalDatasetCreateInput,
  EvalHumanReviewInput,
  EvalRunCreateInput,
} from "./model";

export const evalQueryKeys = {
  datasets: (page: number) => ["admin", "evals", "datasets", page] as const,
  cases: (datasetId: string | null) =>
    ["admin", "evals", "cases", datasetId] as const,
  runs: (datasetId?: string, page = 1, pageSize = 20) =>
    ["admin", "evals", "runs", datasetId ?? "all", page, pageSize] as const,
  trials: (runId: string | null) =>
    ["admin", "evals", "trials", runId] as const,
  trialDetail: (trialId: string | null) =>
    ["admin", "evals", "trial-detail", trialId] as const,
};

export function useEvalDatasets(page = 1) {
  return useQuery({
    queryKey: evalQueryKeys.datasets(page),
    queryFn: () => listEvalDatasets(page),
  });
}

export function useEvalCases(datasetId: string | null, enabled = true) {
  return useQuery({
    queryKey: evalQueryKeys.cases(datasetId),
    queryFn: () => listEvalCases(datasetId!),
    enabled: Boolean(datasetId) && enabled,
  });
}

export function useEvalRuns(
  datasetId?: string,
  page = 1,
  pageSize = 20,
  enabled = true,
) {
  return useQuery({
    queryKey: evalQueryKeys.runs(datasetId, page, pageSize),
    queryFn: () => listEvalRuns(datasetId, page, pageSize),
    enabled,
    refetchInterval: (query) => {
      const items = query.state.data?.items ?? [];
      const hasActive = items.some(
        (r) => r.status === "queued" || r.status === "running",
      );
      return hasActive ? 3000 : false;
    },
  });
}

export function useEvalTrials(runId: string | null, enabled = true) {
  return useQuery({
    queryKey: evalQueryKeys.trials(runId),
    queryFn: () => listEvalTrials(runId!),
    enabled: Boolean(runId) && enabled,
  });
}

export function useEvalTrialDetail(trialId: string | null, enabled = true) {
  return useQuery({
    queryKey: evalQueryKeys.trialDetail(trialId),
    queryFn: () => getEvalTrialDetail(trialId!),
    enabled: Boolean(trialId) && enabled,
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


export function useSubmitEvalHumanReviewMutation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ trialId, input }: { trialId: string; input: EvalHumanReviewInput }) =>
      submitEvalHumanReview(trialId, input),
    onSuccess: (_data, vars) => {
      void qc.invalidateQueries({ queryKey: evalQueryKeys.trialDetail(vars.trialId) });
      void qc.invalidateQueries({ queryKey: ["admin", "evals", "trials"] });
      void qc.invalidateQueries({ queryKey: ["admin", "evals", "runs"] });
    },
  });
}

export function usePreviewEvalSessionImportMutation() {
  return useMutation({
    mutationFn: (sessionId: string) => previewEvalSessionImport(sessionId),
  });
}

export function useImportEvalSessionCaseMutation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ datasetId, input }: {
      datasetId: string;
      input: { session_id: string; case_key?: string; title?: string; apply_redaction?: boolean };
    }) => importEvalSessionCase(datasetId, input),
    onSuccess: (_data, vars) => {
      void qc.invalidateQueries({ queryKey: evalQueryKeys.cases(vars.datasetId) });
      void qc.invalidateQueries({ queryKey: ["admin", "evals", "datasets"] });
    },
  });
}
