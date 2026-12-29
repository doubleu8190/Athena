import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { describe, expect, it, vi } from "vitest";

import { StudioListPage } from "./StudioListPage";
import { createStudioGraph } from "./api";
import { DiagnosticsDrawer } from "./editor/DiagnosticsDrawer";
import { JsonSpecEditor } from "./editor/JsonSpecEditor";
import { NodeInspector } from "./editor/NodeInspector";
import { applyTraceEventToStatus } from "./hooks";
import { BranchCompareSplitView } from "./timetravel/BranchCompareSplitView";
import { StateDiffViewer } from "./timetravel/StateDiffViewer";
import type { GraphSpec, StudioCheckpointDiffResponse } from "./types";

const TEMPLATE_SPEC: GraphSpec = {
  schema_version: 1,
  slug: "actor_critic",
  name: "Actor-Critic 模板",
  entry_node: "actor",
  recursion_limit: 16,
  channels: {
    draft: { type: "last_value", schema_version: 1 },
    critique: { type: "last_value", schema_version: 1 },
  },
  nodes: [
    {
      id: "actor",
      type: "llm_node",
      label: "生成器",
      config: { input_channel: "critique", output_channel: "draft" },
    },
  ],
  edges: [{ id: "e1", from: "actor", to: "__END__", kind: "STATIC" }],
};

vi.mock("./api", async (importOriginal) => {
  const actual = await importOriginal<typeof import("./api")>();
  return {
    ...actual,
    createStudioGraph: vi.fn().mockResolvedValue({ id: "grd_created_1" }),
  };
});

vi.mock("./hooks", async (importOriginal) => {
  const actual = await importOriginal<typeof import("./hooks")>();
  return {
    ...actual,
    useStudioGraphs: () => ({ data: { items: [], total: 0, limit: 20, offset: 0 }, isLoading: false }),
    useStudioCatalog: () => ({
      data: {
        nodes: [],
        reducers: [],
        channel_types: [],
        published_graphs: [],
        templates: [
          {
            id: "tpl_actor_critic",
            slug: "actor_critic",
            name: "Actor-Critic 模板",
            description: "生成器与评审器闭环迭代",
            spec: TEMPLATE_SPEC,
          },
        ],
      },
    }),
  };
});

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

  it("StudioListPage creates workflow from selected built-in template", async () => {
    const queryClient = new QueryClient();
    render(
      <QueryClientProvider client={queryClient}>
        <MemoryRouter>
          <StudioListPage />
        </MemoryRouter>
      </QueryClientProvider>,
    );

    fireEvent.click(screen.getByRole("button", { name: "新建工作流" }));
    const templateSelect = screen.getByLabelText("模板");
    fireEvent.change(templateSelect, { target: { value: "tpl_actor_critic" } });

    const descInput = screen.getByLabelText("描述") as HTMLInputElement;
    expect(descInput.value).toBe("生成器与评审器闭环迭代");

    fireEvent.change(screen.getByLabelText("Slug"), {
      target: { value: "my_actor_critic" },
    });
    fireEvent.change(screen.getByLabelText("名称"), {
      target: { value: "我的生成评审流" },
    });
    fireEvent.click(screen.getByRole("button", { name: "创建" }));

    await waitFor(() => {
      expect(createStudioGraph).toHaveBeenCalledWith({
        slug: "my_actor_critic",
        name: "我的生成评审流",
        description: "生成器与评审器闭环迭代",
        spec: {
          ...TEMPLATE_SPEC,
          slug: "my_actor_critic",
          name: "我的生成评审流",
        },
      });
    });
  });
});
