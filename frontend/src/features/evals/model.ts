import type { BadgeProps } from "../../shared/ui/Badge";

export interface EvalDataset {
  id: string;
  slug: string;
  name: string;
  description: string | null;
  latest_version_no: number;
  draft_dirty: boolean;
  tags: string[];
  created_by: string;
  created_at: string;
  updated_at: string;
}

export interface EvalDatasetListResponse {
  items: EvalDataset[];
  total: number;
  page: number;
  page_size: number;
}

export interface EvalDatasetCreateInput {
  slug: string;
  name: string;
  description?: string;
  tags?: string[];
}

export interface EvalDatasetVersion {
  id: string;
  dataset_id: string;
  version_no: number;
  snapshot_sha256: string;
  case_count: number;
  changelog: string | null;
  created_by: string;
  created_at: string;
}

export type EvalCaseSeverity = "critical" | "normal" | "smoke";

export interface EvalCaseTurn {
  role: string;
  content: string;
}

export interface EvalCaseGraderDef {
  type: "rule" | "llm_judge";
  name: string;
  rule?: string;
  params?: Record<string, unknown>;
  rubric?: string;
  reference_answer?: string;
  pass_threshold?: number;
  weight?: number;
  include_trajectory?: boolean;
}

export interface EvalArtifactPreview {
  id: string;
  mime_type: string;
  byte_size: number;
  sha256: string;
}

export interface EvalRedactionHit {
  type: string;
  placeholder: string;
  count: number;
}

export interface EvalCheckpointPreviewResponse {
  thread_id: string;
  checkpoint_id: string;
  checkpoint_ns: string;
  graph_version_id: string;
  superstep: number;
  redaction_applied: boolean;
  redaction_hits: EvalRedactionHit[];
  channels: Record<string, unknown>;
  artifacts: EvalArtifactPreview[];
  subgraph_namespaces: string[];
  suggested_graders: EvalCaseGraderDef[];
}

export interface EvalCheckpointSnapshotResponse {
  id: string;
  source_thread_id: string | null;
  source_run_id: string | null;
  source_checkpoint_id: string | null;
  source_checkpoint_ns: string;
  source_graph_version_id: string;
  entry_node_id: string | null;
  superstep: number;
  redaction_applied: boolean;
  redaction_summary: Record<string, unknown>[];
  channel_keys: string[];
  artifacts: EvalArtifactPreview[];
  subgraph_namespaces: string[];
  draft_case_id: string | null;
  created_by: string;
  created_at: string;
}

export type EvalExperimentMode = "dataset_ab" | "checkpoint_fork_replay";
export type EvalExperimentStatus =
  | "queued"
  | "running"
  | "completed"
  | "partial_failed"
  | "failed"
  | "cancelled";

export interface EvalVariantSummary {
  id: string;
  variant_key: string;
  label: string;
  is_control: boolean;
  eval_run_id: string;
  eval_run_status: string | null;
  override_graph_version_id: string | null;
  override_model_profile_id: string | null;
  override_prompt_version_id: string | null;
  total_trials: number;
  completed_trials: number;
  passed_trials: number;
  pass_rate: number;
  mean_score: number;
  p50_latency_ms: number;
  p95_latency_ms: number;
  avg_supersteps: number;
  total_input_tokens: number;
  total_output_tokens: number;
  total_cost_usd: number | string;
}

export interface EvalExperiment {
  id: string;
  name: string;
  description: string | null;
  mode: EvalExperimentMode;
  dataset_id: string | null;
  dataset_version_id: string | null;
  control_variant_id: string | null;
  status: EvalExperimentStatus;
  variants: EvalVariantSummary[];
  summary_diff: Record<string, unknown>;
  created_by: string;
  created_at: string;
  finished_at: string | null;
}

export interface EvalExperimentListResponse {
  items: EvalExperiment[];
  total: number;
  page: number;
  page_size: number;
}

export interface EvalVariantDelta {
  variant_key: string;
  pass_rate_delta: number;
  mean_score_delta: number;
  p50_latency_delta_ms: number;
  avg_supersteps_delta: number;
  cost_delta_usd: number | string;
  improved_count: number;
  regressed_count: number;
  unchanged_count: number;
}

export interface EvalCaseVariantOutcome {
  variant_key: string;
  trial_id: string;
  status: string | null;
  passed: boolean | null;
  score: number | null;
  latency_ms: number | null;
  avg_supersteps: number | null;
  input_tokens: number | null;
  output_tokens: number | null;
  cost_usd: number | string | null;
  visited_nodes: string[];
  added_nodes: string[];
  removed_nodes: string[];
  branch_id: string | null;
  thread_id: string | null;
  head_checkpoint_id: string | null;
}

export interface EvalCaseComparisonRow {
  case_key: string;
  title: string;
  outcome_kind: "improved" | "regressed" | "diverged" | "unchanged" | string;
  variants: Record<string, EvalCaseVariantOutcome>;
}

export interface EvalExperimentReportResponse {
  experiment: EvalExperiment;
  deltas: EvalVariantDelta[];
  cases: EvalCaseComparisonRow[];
}

export interface EvalBranchDiffResponse {
  experiment_id: string;
  case_key: string;
  control_variant_key: string;
  treatment_variant_key: string;
  control_thread_id: string | null;
  control_branch_id: string | null;
  control_head_checkpoint_id: string | null;
  treatment_thread_id: string | null;
  treatment_branch_id: string | null;
  treatment_head_checkpoint_id: string | null;
  control_nodes: string[];
  treatment_nodes: string[];
  added_nodes: string[];
  removed_nodes: string[];
  first_divergent_index: number | null;
  channel_diffs: {
    channel: string;
    status: "ADDED" | "REMOVED" | "MODIFIED" | "UNCHANGED" | string;
    before?: unknown;
    after?: unknown;
  }[];
}

export interface EvalForkReplayInput {
  name: string;
  description?: string;
  samples: {
    snapshot_id?: string;
    thread_id?: string;
    checkpoint_id?: string;
    checkpoint_ns?: string;
    target_node_id?: string;
    case_key?: string;
    title?: string;
    apply_redaction?: boolean;
  }[];
  variants: {
    variant_key: string;
    label: string;
    is_control: boolean;
    execution_overrides: Record<string, unknown>;
  }[];
  graders?: EvalCaseGraderDef[];
  trials_per_case?: number;
}

export interface EvalAssertionValidateResponse {
  valid: boolean;
  errors: string[];
}

export interface EvalCase {
  id: string;
  dataset_id: string;
  case_key: string;
  title: string;
  category: string | null;
  severity: EvalCaseSeverity;
  enabled: boolean;
  context_setup: Record<string, unknown>;
  turns: EvalCaseTurn[];
  tool_mocks: Record<string, unknown>[];
  approval_policy: Record<string, unknown>;
  graders: EvalCaseGraderDef[];
  source_session_id: string | null;
  sort_order: number;
  created_at: string;
  updated_at: string;
}

export interface EvalCaseListResponse {
  items: EvalCase[];
  total: number;
}

export interface EvalCaseCreateInput {
  case_key: string;
  title: string;
  category?: string;
  severity?: EvalCaseSeverity;
  enabled?: boolean;
  context_setup?: Record<string, unknown>;
  turns: EvalCaseTurn[];
  graders?: EvalCaseGraderDef[];
}

export interface EvalRunSummaryMetrics {
  total_trials?: number;
  completed_trials?: number;
  passed_trials?: number;
  failed_trials?: number;
  pass_rate?: number;
  case_count?: number;
  case_pass_at_k?: number;
  case_pass_pow_k?: number;
  mean_score?: number;
  p50_latency_ms?: number;
  p95_latency_ms?: number;
  total_input_tokens?: number;
  total_output_tokens?: number;
  total_cost_usd?: number;
  human_reviewed_count?: number | null;
  judge_human_agreement_rate?: number | null;
}

export interface EvalRun {
  id: string;
  name: string;
  dataset_id: string;
  dataset_version_id: string;
  baseline_run_id: string | null;
  baseline: boolean;
  execution_overrides: Record<string, unknown>;
  judge_config: Record<string, unknown>;
  trials_per_case: number;
  budget_config: Record<string, unknown>;
  status: string;
  summary_metrics: EvalRunSummaryMetrics;
  trigger_source: string;
  git_commit: string | null;
  triggered_by: string;
  started_at: string | null;
  finished_at: string | null;
  created_at: string;
  updated_at: string;
}

export interface EvalRunListResponse {
  items: EvalRun[];
  total: number;
  page: number;
  page_size: number;
  recommended_baseline?: EvalRun | null;
}

export interface EvalRunCreateInput {
  dataset_id: string;
  name?: string;
  trials_per_case?: number;
  execution_overrides?: Record<string, unknown>;
  judge_config?: Record<string, unknown>;
  budget_config?: Record<string, unknown>;
}

export interface EvalTrial {
  id: string;
  eval_run_id: string;
  draft_case_id: string;
  case_key: string;
  case_title: string;
  version_case_id: string;
  trial_index: number;
  session_id: string | null;
  run_ids: string[];
  status: string;
  latency_ms: number | null;
  grading_latency_ms?: number | null;
  input_tokens: number;
  output_tokens: number;
  total_cost_usd: number;
  trajectory_summary: Record<string, unknown>;
  auto_score: number | null;
  auto_passed: boolean | null;
  human_override_score: number | null;
  human_override_passed: boolean | null;
  final_passed: boolean | null;
  error_message: string | null;
  created_at: string;
  finished_at: string | null;
}

export interface EvalTrialListResponse {
  items: EvalTrial[];
  total: number;
  page: number;
  page_size: number;
}

export interface EvalGraderResult {
  id: string;
  trial_id: string;
  grader_name: string;
  grader_type: string;
  score: number;
  max_score: number;
  passed: boolean;
  reasoning: string | null;
  evidence: Record<string, unknown>;
  judge_model_profile_id: string | null;
  reviewer_id: string | null;
  created_at: string;
}

export interface EvalTrialMessageView {
  id: string;
  role: string;
  content: string;
  sequence: number;
  created_at: string;
}

export interface EvalTrialToolCallView {
  id: string;
  tool_id: string;
  function_name: string;
  status: string;
  mocked: boolean;
  outcome: Record<string, unknown>;
  started_at: string | null;
  finished_at: string | null;
}

export interface EvalTrialDetailResponse {
  trial: EvalTrial;
  messages: EvalTrialMessageView[];
  tool_calls: EvalTrialToolCallView[];
  grader_results: EvalGraderResult[];
}

export function evalRunStatusBadge(status: string): {
  label: string;
  variant: NonNullable<BadgeProps["variant"]>;
} {
  switch (status) {
    case "completed":
      return { label: "已完成", variant: "success" };
    case "running":
      return { label: "运行中", variant: "info" };
    case "queued":
      return { label: "排队中", variant: "neutral" };
    case "failed":
    case "budget_exceeded":
      return { label: status === "budget_exceeded" ? "预算熔断" : "失败", variant: "danger" };
    case "cancelled":
      return { label: "已取消", variant: "warning" };
    default:
      return { label: status, variant: "neutral" };
  }
}

export function evalTrialStatusBadge(
  status: string,
  finalPassed?: boolean | null,
): {
  label: string;
  variant: NonNullable<BadgeProps["variant"]>;
} {
  const variant: NonNullable<BadgeProps["variant"]> =
    finalPassed === true
      ? "success"
      : finalPassed === false
        ? "danger"
        : status === "running" || status === "grading"
          ? "info"
          : status === "cancelled"
            ? "warning"
            : "neutral";

  switch (status) {
    case "pending":
      return { label: "待执行", variant };
    case "running":
      return { label: "执行中", variant };
    case "awaiting_grading":
      return { label: "待评判", variant };
    case "grading":
      return { label: "评判中", variant };
    case "completed":
      return { label: "已完成", variant };
    case "failed":
      return { label: "失败", variant };
    case "timeout":
      return { label: "超时", variant };
    case "cancelled":
      return { label: "已取消", variant };
    default:
      return { label: status, variant };
  }
}

export function formatPercent(value: number | undefined | null): string {
  if (value === undefined || value === null || Number.isNaN(value)) {
    return "—";
  }
  return `${(value * 100).toFixed(1)}%`;
}

export interface EvalCaseMetrics {
  case_key: string;
  title: string;
  samples: number;
  pass_rate: number;
  pass_at_k: boolean;
  pass_pow_k: boolean;
  mean_score: number;
  mean_latency_ms: number;
  mean_tokens: number;
}

export interface EvalRunComparison {
  run_id: string;
  baseline_run_id: string;
  cases: {
    case_id: string;
    change: "ADDED" | "REMOVED" | "REGRESSED" | "IMPROVED" | "PASSING" | "FAILING";
    baseline: EvalCaseMetrics | null;
    current: EvalCaseMetrics | null;
  }[];
}


export interface EvalHumanReviewInput {
  score?: number;
  passed: boolean;
  reasoning?: string;
}

export interface EvalSessionRedactionHit {
  type: string;
  placeholder: string;
  count: number;
}

export interface EvalSessionImportPreview {
  session_id: string;
  suggested_case_key: string;
  suggested_title: string;
  context_setup: Record<string, unknown>;
  turns: EvalCaseTurn[];
  suggested_tool_mocks: Record<string, unknown>[];
  suggested_graders: EvalCaseGraderDef[];
  preview_messages: EvalTrialMessageView[];
  observed_tools: string[];
  redactions: EvalSessionRedactionHit[];
}

export interface EvalSessionImportResponse {
  eval_case: EvalCase;
  redactions: EvalSessionRedactionHit[];
}

export interface EvalCostReport {
  days: number;
  dataset_id: string | null;
  run_count: number;
  trial_count: number;
  total_input_tokens: number;
  total_output_tokens: number;
  total_tokens: number;
  total_cost_usd: number;
  avg_cost_per_run_usd: number;
  avg_tokens_per_trial: number;
  daily: {
    date: string;
    run_count: number;
    trial_count: number;
    input_tokens: number;
    output_tokens: number;
    total_cost_usd: number;
    pass_rate: number;
  }[];
  by_dataset: {
    dataset_id: string;
    dataset_name: string;
    run_count: number;
    trial_count: number;
    input_tokens: number;
    output_tokens: number;
    total_cost_usd: number;
  }[];
}
