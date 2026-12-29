import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useState } from "react";
import { MemoryRouter } from "react-router-dom";
import { describe, expect, it, vi } from "vitest";

import { StudioListPage } from "./StudioListPage";
import { createStudioGraph } from "./api";
import { DiagnosticsDrawer } from "./editor/DiagnosticsDrawer";
import { END_NODE_ID, buildCanvasTopology } from "./editor/GraphCanvas";
import { JsonSpecEditor } from "./editor/JsonSpecEditor";
import { NodeInspector } from "./editor/NodeInspector";
import { applyTraceEventToStatus } from "./hooks";
import {
  applyTemplateToSpec,
  suggestTemplateGraphMeta,
  summarizeTemplate,
} from "./templates";
import { BranchCompareSplitView } from "./timetravel/BranchCompareSplitView";
import { StateDiffViewer } from "./timetravel/StateDiffViewer";
import type {
  GraphSpec,
  NodeSpec,
  StudioCheckpointDiffResponse,
} from "./types";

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

  it("NodeInspector updates model selections through the shared Select", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();

    function ModelInspector() {
      const [node, setNode] = useState<NodeSpec>({
        id: "model",
        type: "llm_node",
        config: {},
      });
      return (
        <NodeInspector
          allNodeIds={["model"]}
          catalog={{
            nodes: [],
            reducers: [],
            channel_types: [],
            published_graphs: [],
            model_profiles: [
              { id: "model_primary", name: "主模型", model: "atlas-main" },
            ],
            prompt_versions: [],
          }}
          isEntry
          node={node}
          onChangeNode={(next) => {
            onChange(next);
            setNode(next);
          }}
          onDeleteNode={vi.fn()}
          onSetEntry={vi.fn()}
        />
      );
    }

    render(
      <ModelInspector />,
    );

    const modelSelect = screen.getByRole("combobox", { name: "模型" });
    expect(modelSelect).toHaveTextContent("默认模型");
    await user.click(modelSelect);
    await user.click(screen.getByRole("option", { name: "主模型 (atlas-main)" }));
    expect(onChange).toHaveBeenLastCalledWith(
      expect.objectContaining({
        config: expect.objectContaining({ model_profile_id: "model_primary" }),
      }),
    );

    await user.click(screen.getByRole("combobox", { name: "模型" }));
    await user.click(screen.getByRole("option", { name: "默认模型" }));
    expect(onChange).toHaveBeenLastCalledWith(
      expect.objectContaining({
        config: expect.objectContaining({ model_profile_id: undefined }),
      }),
    );
  });

  it("NodeInspector updates router targets through the shared Select", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    render(
      <NodeInspector
        allNodeIds={["router", "approval"]}
        isEntry
        node={{
          id: "router",
          type: "branch_router_node",
          label: "路由",
          config: {
            cases: [{ id: "case_1", expr: "true", target: "__END__" }],
            default_target: "__END__",
          },
        }}
        onChangeNode={onChange}
        onDeleteNode={vi.fn()}
        onSetEntry={vi.fn()}
      />,
    );

    await user.click(screen.getByRole("combobox", { name: "条件目标 1" }));
    await user.click(screen.getByRole("option", { name: "→ approval" }));
    expect(onChange).toHaveBeenLastCalledWith(
      expect.objectContaining({
        config: expect.objectContaining({
          cases: [{ id: "case_1", expr: "true", target: "approval" }],
        }),
      }),
    );

    await user.click(screen.getByRole("combobox", { name: "默认目标" }));
    await user.click(screen.getByRole("option", { name: "approval" }));
    expect(onChange).toHaveBeenLastCalledWith(
      expect.objectContaining({
        config: expect.objectContaining({ default_target: "approval" }),
      }),
    );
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
    const user = userEvent.setup();
    const queryClient = new QueryClient();
    render(
      <QueryClientProvider client={queryClient}>
        <MemoryRouter>
          <StudioListPage />
        </MemoryRouter>
      </QueryClientProvider>,
    );

    fireEvent.click(screen.getByRole("button", { name: "新建工作流" }));
    const templateSelect = screen.getByRole("combobox", { name: "模板" });
    await user.click(templateSelect);
    await user.click(
      screen.getByRole("option", { name: "Actor-Critic 模板" }),
    );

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

  it("buildCanvasTopology derives router edges, reject edges and END node", () => {
    const planSpec: GraphSpec = {
      schema_version: 1,
      slug: "plan_and_execute",
      name: "Plan-and-Execute",
      entry_node: "planner",
      nodes: [
        { id: "planner", type: "llm_node", label: "规划器" },
        {
          id: "plan_review",
          type: "human_task_node",
          label: "计划审阅",
          config: { on_reject_target: "planner" },
        },
        {
          id: "replan_router",
          type: "branch_router_node",
          label: "继续执行路由",
          config: {
            cases: [
              { id: "continue_exec", expr: "true", target: "executor" },
            ],
            default_target: "__END__",
          },
        },
        { id: "executor", type: "llm_node", label: "执行器" },
      ],
      edges: [{ id: "e1", from: "planner", to: "plan_review", kind: "STATIC" }],
    };

    const topology = buildCanvasTopology(planSpec);
    expect(topology.hasEndNode).toBe(true);
    expect(topology.nodeIds).toContain(END_NODE_ID);
    expect(
      topology.edges.some(
        (e) =>
          e.kind === "REJECT" &&
          e.from === "plan_review" &&
          e.to === "planner",
      ),
    ).toBe(true);
    expect(
      topology.edges.some(
        (e) =>
          e.kind === "ROUTE" &&
          e.from === "replan_router" &&
          e.to === "executor" &&
          e.label === "continue_exec",
      ),
    ).toBe(true);
    expect(
      topology.edges.some(
        (e) =>
          e.kind === "ROUTE_DEFAULT" &&
          e.from === "replan_router" &&
          e.to === END_NODE_ID,
      ),
    ).toBe(true);
  });

  it("template helpers derive pattern tags, unique slug and apply cleanly", () => {
    const fanOutTemplate = {
      id: "tpl_sup",
      slug: "supervisor_map_reduce",
      name: "Supervisor Map-Reduce 模板",
      description: "扇出汇总",
      spec: {
        schema_version: 1,
        slug: "supervisor_map_reduce",
        name: "Supervisor Map-Reduce 模板",
        entry_node: "sup",
        nodes: [
          { id: "sup", type: "llm_node" },
          { id: "a", type: "llm_node" },
          { id: "b", type: "llm_node" },
        ],
        edges: [
          { id: "e1", from: "sup", to: "a", kind: "STATIC" as const },
          { id: "e2", from: "sup", to: "b", kind: "STATIC" as const },
        ],
      },
    };

    const summary = summarizeTemplate(fanOutTemplate);
    expect(summary.nodeCount).toBe(3);
    expect(summary.patternTags).toContain("并行扇出");

    const suggestion = suggestTemplateGraphMeta(fanOutTemplate, [
      "supervisor_map_reduce",
    ]);
    expect(suggestion.slug).toBe("supervisor_map_reduce_1");

    const applied = applyTemplateToSpec(
      { ...SAMPLE_SPEC, slug: "custom_slug", name: "自定义工作流" },
      fanOutTemplate,
    );
    expect(applied.slug).toBe("custom_slug");
    expect(applied.name).toBe("自定义工作流");
    expect(applied.entry_node).toBe("sup");
    expect(applied.nodes).toHaveLength(3);
  });
});
