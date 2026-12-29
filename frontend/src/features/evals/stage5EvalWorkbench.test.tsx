import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { CheckpointImportDrawer } from "./CheckpointImportDrawer";
import { ExperimentComparisonView } from "./ExperimentComparisonView";
import { ExperimentsPanel } from "./ExperimentsPanel";
import { TrajectoryAssertionEditor } from "./TrajectoryAssertionEditor";

const apiMocks = vi.hoisted(() => ({
  validateEvalAssertions: vi.fn(),
  previewCheckpointSnapshot: vi.fn(),
  createCheckpointSnapshot: vi.fn(),
  listEvalExperiments: vi.fn(),
  cancelEvalExperiment: vi.fn(),
  createDatasetExperiment: vi.fn(),
  getEvalExperimentReport: vi.fn(),
  getEvalCaseBranchDiff: vi.fn(),
}));

vi.mock("./api", () => ({
  validateEvalAssertions: apiMocks.validateEvalAssertions,
  previewCheckpointSnapshot: apiMocks.previewCheckpointSnapshot,
  createCheckpointSnapshot: apiMocks.createCheckpointSnapshot,
  listEvalExperiments: apiMocks.listEvalExperiments,
  cancelEvalExperiment: apiMocks.cancelEvalExperiment,
  createDatasetExperiment: apiMocks.createDatasetExperiment,
  getEvalExperimentReport: apiMocks.getEvalExperimentReport,
  getEvalCaseBranchDiff: apiMocks.getEvalCaseBranchDiff,
}));

function renderWithQuery(ui: React.ReactElement) {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  return render(
    <QueryClientProvider client={client}>{ui}</QueryClientProvider>,
  );
}

describe("Stage 5 Eval Workbench", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("validates and appends trajectory CEL assertion", async () => {
    apiMocks.validateEvalAssertions.mockResolvedValue({
      valid: true,
      errors: [],
    });
    const onChange = vi.fn();
    render(<TrajectoryAssertionEditor onChange={onChange} value={[]} />);

    fireEvent.change(screen.getByPlaceholderText("断言名称"), {
      target: { value: "max_steps_check" },
    });
    fireEvent.change(
      screen.getByPlaceholderText(/trajectory\.supersteps/),
      { target: { value: "trajectory.supersteps <= 6" } },
    );
    fireEvent.click(screen.getByRole("button", { name: "校验并添加" }));

    await waitFor(() => {
      expect(onChange).toHaveBeenCalledWith([
        {
          type: "rule",
          name: "max_steps_check",
          rule: "cel_assertion",
          params: { expr: "trajectory.supersteps <= 6" },
        },
      ]);
    });
    expect(screen.getByText(/校验通过并已添加/)).toBeInTheDocument();
  });

  it("shows validation error when CEL assertion is invalid", async () => {
    apiMocks.validateEvalAssertions.mockResolvedValue({
      valid: false,
      errors: ["[1] eval_case_cel_assertion_invalid"],
    });
    const onChange = vi.fn();
    render(<TrajectoryAssertionEditor onChange={onChange} value={[]} />);

    fireEvent.click(screen.getByRole("button", { name: "校验并添加" }));
    await waitFor(() => {
      expect(
        screen.getByText(/eval_case_cel_assertion_invalid/),
      ).toBeInTheDocument();
    });
    expect(onChange).not.toHaveBeenCalled();
  });

  it("switches trajectory assertion rule through the shared Select", async () => {
    const user = userEvent.setup();
    apiMocks.validateEvalAssertions.mockResolvedValue({
      valid: true,
      errors: [],
    });
    const onChange = vi.fn();
    render(<TrajectoryAssertionEditor onChange={onChange} value={[]} />);

    const ruleSelect = screen.getByRole("combobox", { name: "断言类型" });
    expect(ruleSelect).toHaveTextContent("cel_assertion");

    await user.click(ruleSelect);
    await user.click(screen.getByRole("option", { name: "max_supersteps" }));
    expect(ruleSelect).toHaveTextContent("max_supersteps");

    fireEvent.change(
      screen.getByPlaceholderText("输入节点/子图列表（逗号分隔）或数值阈值"),
      { target: { value: "5" } },
    );
    fireEvent.click(screen.getByRole("button", { name: "校验并添加" }));

    await waitFor(() => {
      expect(onChange).toHaveBeenCalledWith([
        {
          type: "rule",
          name: "max_supersteps_1",
          rule: "max_supersteps",
          params: { max_supersteps: 5 },
        },
      ]);
    });
  });

  it("previews redacted checkpoint and imports snapshot", async () => {
    apiMocks.previewCheckpointSnapshot.mockResolvedValue({
      thread_id: "thr_1",
      checkpoint_id: "ckpt_1",
      checkpoint_ns: "",
      graph_version_id: "gv_1",
      superstep: 2,
      redaction_applied: true,
      redaction_hits: [{ type: "email", placeholder: "[REDACTED_EMAIL]", count: 1 }],
      channels: { working_context: "[REDACTED_EMAIL]" },
      artifacts: [],
      subgraph_namespaces: [],
      suggested_graders: [{ type: "rule", name: "suggested_max_supersteps" }],
    });
    apiMocks.createCheckpointSnapshot.mockResolvedValue({ id: "esnap_1" });
    const onImported = vi.fn();
    const onOpenChange = vi.fn();

    render(
      <CheckpointImportDrawer
        defaultCheckpointId="ckpt_1"
        defaultThreadId="thr_1"
        onImported={onImported}
        onOpenChange={onOpenChange}
        open
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: "脱敏预览" }));
    await waitFor(() => {
      expect(screen.getByText(/脱敏命中：email\(1\)/)).toBeInTheDocument();
    });

    fireEvent.click(screen.getByRole("button", { name: "固化并导入快照" }));
    await waitFor(() => {
      expect(onImported).toHaveBeenCalledWith({ id: "esnap_1" });
    });
  });

  it("lists experiments and cancels running experiment", async () => {
    apiMocks.listEvalExperiments.mockResolvedValue({
      items: [
        {
          id: "eexp_1",
          name: "Prompt A/B",
          description: null,
          mode: "checkpoint_fork_replay",
          dataset_id: "eds_1",
          dataset_version_id: "edv_1",
          control_variant_id: "ev_1",
          status: "running",
          variants: [{ id: "ev_1" }, { id: "ev_2" }],
          summary_diff: {},
          created_by: "admin",
          created_at: "2026-12-26T00:00:00Z",
          finished_at: null,
        },
      ],
      total: 1,
      page: 1,
      page_size: 20,
    });
    apiMocks.cancelEvalExperiment.mockResolvedValue({
      id: "eexp_1",
      status: "cancelled",
    });

    renderWithQuery(<ExperimentsPanel />);
    expect(await screen.findByText("Prompt A/B")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "取消" }));
    await waitFor(() => {
      expect(apiMocks.cancelEvalExperiment).toHaveBeenCalledWith("eexp_1");
    });
  });

  it("renders experiment comparison view with deltas and case rows", async () => {
    apiMocks.getEvalExperimentReport.mockResolvedValue({
      experiment: {
        id: "eexp_1",
        name: "Graph V1 vs V2",
        description: null,
        mode: "checkpoint_fork_replay",
        dataset_id: "eds_1",
        dataset_version_id: "edv_1",
        control_variant_id: "ev_1",
        status: "completed",
        variants: [
          {
            id: "ev_1",
            variant_key: "control",
            label: "V1",
            is_control: true,
            eval_run_id: "er_1",
            eval_run_status: "completed",
            override_graph_version_id: "gv_1",
            override_model_profile_id: null,
            override_prompt_version_id: null,
            total_trials: 1,
            completed_trials: 1,
            passed_trials: 0,
            pass_rate: 0,
            mean_score: 0,
            p50_latency_ms: 100,
            p95_latency_ms: 100,
            avg_supersteps: 2,
            total_input_tokens: 100,
            total_output_tokens: 50,
            total_cost_usd: "0.01",
          },
          {
            id: "ev_2",
            variant_key: "treatment",
            label: "V2",
            is_control: false,
            eval_run_id: "er_2",
            eval_run_status: "completed",
            override_graph_version_id: "gv_2",
            override_model_profile_id: null,
            override_prompt_version_id: null,
            total_trials: 1,
            completed_trials: 1,
            passed_trials: 1,
            pass_rate: 1,
            mean_score: 1,
            p50_latency_ms: 90,
            p95_latency_ms: 90,
            avg_supersteps: 3,
            total_input_tokens: 120,
            total_output_tokens: 60,
            total_cost_usd: "0.02",
          },
        ],
        summary_diff: {},
        created_by: "admin",
        created_at: "2026-12-26T00:00:00Z",
        finished_at: "2026-12-26T00:01:00Z",
      },
      deltas: [
        {
          variant_key: "treatment",
          pass_rate_delta: 1,
          mean_score_delta: 1,
          p50_latency_delta_ms: -10,
          avg_supersteps_delta: 1,
          cost_delta_usd: "0.01",
          improved_count: 1,
          regressed_count: 0,
          unchanged_count: 0,
        },
      ],
      cases: [
        {
          case_key: "case_1",
          title: "Case 1",
          outcome_kind: "improved",
          variants: {
            control: {
              variant_key: "control",
              trial_id: "t_1",
              status: "completed",
              passed: false,
              score: 0,
              latency_ms: 100,
              avg_supersteps: 2,
              input_tokens: 100,
              output_tokens: 50,
              cost_usd: "0.01",
              visited_nodes: ["plan"],
              added_nodes: [],
              removed_nodes: [],
              branch_id: "br_1",
              thread_id: "thr_1",
              head_checkpoint_id: "ck_1",
            },
            treatment: {
              variant_key: "treatment",
              trial_id: "t_2",
              status: "completed",
              passed: true,
              score: 1,
              latency_ms: 90,
              avg_supersteps: 3,
              input_tokens: 120,
              output_tokens: 60,
              cost_usd: "0.02",
              visited_nodes: ["plan", "verify"],
              added_nodes: ["verify"],
              removed_nodes: [],
              branch_id: "br_2",
              thread_id: "thr_2",
              head_checkpoint_id: "ck_2",
            },
          },
        },
      ],
    });

    renderWithQuery(
      <ExperimentComparisonView experimentId="eexp_1" onBack={vi.fn()} />,
    );
    expect(await screen.findByText("Graph V1 vs V2")).toBeInTheDocument();
    expect(screen.getByText("case_1")).toBeInTheDocument();
    expect(screen.getByText("+verify")).toBeInTheDocument();
  });
});
