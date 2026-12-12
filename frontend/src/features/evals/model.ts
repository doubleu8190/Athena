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
