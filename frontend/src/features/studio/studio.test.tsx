import { fireEvent, render, screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import { DiagnosticsDrawer } from "./editor/DiagnosticsDrawer";
import { JsonSpecEditor } from "./editor/JsonSpecEditor";
import { NodeInspector } from "./editor/NodeInspector";
import { applyTraceEventToStatus } from "./hooks";
import { BranchCompareSplitView } from "./timetravel/BranchCompareSplitView";
import { StateDiffViewer } from "./timetravel/StateDiffViewer";
import type { GraphSpec, StudioCheckpointDiffResponse } from "./types";

const SAMPLE_SPEC: GraphSpec = {
  schema_version: 1,
  slug: "demo_flow",
  name: "Demo",
  entry_node: "router",
  nodes: [
    {
      id: "router",
      type: "branch_router_node",
      label: "路由",
      config: { default_target: "__END__", cases: [] },
    },
  ],
  edges: [],
};

describe("Graph Studio components", () => {
  it("DiagnosticsDrawer highlights errors and triggers node selection", () => {
    const onSelect = vi.fn();
    render(
      <DiagnosticsDrawer
        diagnostics={[
          {
            severity: "ERROR",
            code: "CEL_BOOL_INVALID",
            message: "表达式返回非布尔类型",
            node_id: "router",
            edge_id: "",
            json_pointer: "/nodes/0/config/cases/0/expr",
            field: "expr",
          },
        ]}
        onSelectNode={onSelect}
      />,
    );
    fireEvent.click(screen.getByText(/表达式返回非布尔类型/));
    expect(onSelect).toHaveBeenCalledWith("router");
  });

  it("JsonSpecEditor validates JSON and syncs back to canvas", () => {
    const onApply = vi.fn();
    render(<JsonSpecEditor onApply={onApply} spec={SAMPLE_SPEC} />);
    const textarea = screen.getByLabelText("GraphSpec JSON");

    fireEvent.change(textarea, { target: { value: "{invalid json" } });
    fireEvent.click(screen.getByRole("button", { name: "同步到画布" }));
    expect(screen.getByRole("alert")).toBeInTheDocument();
    expect(onApply).not.toHaveBeenCalled();

    const updated: GraphSpec = { ...SAMPLE_SPEC, name: "Updated" };
    fireEvent.change(textarea, {
      target: { value: JSON.stringify(updated, null, 2) },
    });
    fireEvent.click(screen.getByRole("button", { name: "同步到画布" }));
    expect(onApply).toHaveBeenCalledWith(updated);
  });

  it("applyTraceEventToStatus transitions node live states", () => {
    let statuses = applyTraceEventToStatus({}, {
      mode: "trace",
      event: "node_started",
      checkpoint_ns: "",
      superstep: 1,
      node_id: "router",
      seq: 1,
      payload: {},
    });
    expect(statuses.router).toBe("RUNNING");

    statuses = applyTraceEventToStatus(statuses, {
      mode: "trace",
      event: "node_completed",
      checkpoint_ns: "",
      superstep: 1,
      node_id: "router",
      seq: 2,
      payload: {},
    });
    expect(statuses.router).toBe("SUCCEEDED");

    statuses = applyTraceEventToStatus(statuses, {
      mode: "trace",
      event: "interrupt_raised",
      checkpoint_ns: "",
      superstep: 2,
      node_id: "approval",
      seq: 3,
      payload: {},
    });
    expect(statuses.approval).toBe("INTERRUPTED");
  });

  it("StateDiffViewer renders UNCHANGED and MODIFIED channels", () => {
    const diff: StudioCheckpointDiffResponse = {
      checkpoint_id: "ck_2",
      compare_to_checkpoint_id: "ck_1",
      checkpoint_ns: "",
      thread_id: "thr_1",
      superstep: 2,
      diffs: [
        {
          channel: "working_context",
          status: "UNCHANGED",
          before_version: 1,
          after_version: 1,
        },
        {
          channel: "risk_level",
          status: "MODIFIED",
          before_version: 1,
          after_version: 2,
          before: "LOW",
          after: "HIGH",
        },
      ],
    };
    render(<StateDiffViewer diff={diff} />);
    expect(screen.getByText("working_context")).toBeInTheDocument();
    expect(screen.getByText("UNCHANGED")).toBeInTheDocument();
    expect(screen.getByText("MODIFIED")).toBeInTheDocument();
    expect(screen.getByText(/"HIGH"/)).toBeInTheDocument();
  });

  it("NodeInspector provides structured CEL router editor", () => {
    const onChange = vi.fn();
    render(
      <NodeInspector
        allNodeIds={["router", "approval"]}
        isEntry
        node={SAMPLE_SPEC.nodes[0]}
        onChangeNode={onChange}
        onDeleteNode={vi.fn()}
        onSetEntry={vi.fn()}
      />,
    );
    fireEvent.click(screen.getByRole("button", { name: "新增条件" }));
    expect(onChange).toHaveBeenCalledTimes(1);
    const updated = onChange.mock.calls[0][0];
    expect(updated.config.cases).toHaveLength(1);
  });

  it("BranchCompareSplitView renders both branch columns", () => {
    render(
      <BranchCompareSplitView
        leftMetrics={[
          {
            id: "m1",
            checkpoint_ns: "",
            superstep: 1,
            node_id: "approval",
            duration_ms: 120,
            ttft_ms: null,
            input_tokens: 10,
            cached_input_tokens: 0,
            output_tokens: 5,
            error_code: null,
            execution_epoch: 1,
            created_at: "",
          },
        ]}
        leftTitle="基线分支"
        rightMetrics={[]}
        rightTitle="对照分支"
      />,
    );
    expect(screen.getByText("基线分支")).toBeInTheDocument();
    expect(screen.getByText("对照分支")).toBeInTheDocument();
    expect(screen.getByText("S1 · approval")).toBeInTheDocument();
  });
});
