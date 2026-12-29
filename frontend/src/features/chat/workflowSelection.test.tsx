import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { describe, expect, it, vi } from "vitest";

import { TooltipProvider } from "../../shared/ui";
import { ChatHeader } from "./ChatHeader";
import {
  ExecutionProgressAccordion,
  extractWorkflowNodeSteps,
} from "./ExecutionProgressAccordion";
import {
  INITIAL_RUN_STREAM_STATE,
  MAX_RUN_STREAM_EVENTS,
  runStreamReducer,
  type RunStreamState,
} from "./runStream";
import { WorkflowSelectorPopover } from "./WorkflowSelectorPopover";
import type { Run, RunEvent } from "./model";

const mockUsePublishedWorkflows = vi.fn();

vi.mock("../workflows/hooks", () => ({
  usePublishedWorkflows: () => mockUsePublishedWorkflows(),
}));

vi.mock("../projects/hooks", () => ({
  useProjectDirectory: () => ({ data: [], isLoading: false }),
}));

vi.mock("../files/hooks", () => ({
  useSessionFiles: () => ({ data: { items: [] }, isLoading: false }),
}));

vi.mock("../sessions/hooks", () => ({
  useUpdateSessionMutation: () => ({
    isPending: false,
    mutateAsync: vi.fn(),
    reset: vi.fn(),
  }),
  useDeleteSessionMutation: () => ({
    isPending: false,
    mutateAsync: vi.fn(),
    reset: vi.fn(),
  }),
  useDeleteAnySessionMutation: () => ({
    isPending: false,
    mutateAsync: vi.fn(),
    reset: vi.fn(),
  }),
}));

vi.mock("./hooks", () => ({
  useRunToolCalls: () => ({
    data: { pages: [{ items: [] }] },
    isError: false,
    isFetching: false,
    hasNextPage: false,
    fetchNextPage: vi.fn(),
  }),
}));

describe("Workflow selection and chat integration", () => {
  it("WorkflowSelectorPopover lists published workflows and selects version", () => {
    mockUsePublishedWorkflows.mockReturnValue({
      data: {
        items: [
          {
            id: "grd_1",
            slug: "plan_and_execute",
            name: "计划执行工作流",
            description: "先规划再人工审阅后执行",
            active_version_id: "grv_pub_1",
            node_count: 6,
            has_human_task: true,
          },
        ],
      },
      isError: false,
      isLoading: false,
      refetch: vi.fn(),
    });
    const onChange = vi.fn();
    const queryClient = new QueryClient();
    render(
      <QueryClientProvider client={queryClient}>
        <WorkflowSelectorPopover onChange={onChange} value={null} />
      </QueryClientProvider>,
    );

    fireEvent.click(screen.getByRole("button", { name: "选择工作流：标准对话" }));
    expect(screen.getByText("计划执行工作流")).toBeInTheDocument();
    expect(screen.getByText("人工审阅")).toBeInTheDocument();

    fireEvent.click(screen.getByText("计划执行工作流"));
    expect(onChange).toHaveBeenCalledWith("grv_pub_1");
  });

  it("ChatHeader renders read-only workflow badge when session binds a workflow", () => {
    const queryClient = new QueryClient();
    render(
      <QueryClientProvider client={queryClient}>
        <TooltipProvider>
          <MemoryRouter>
            <ChatHeader
              hasActiveRun={false}
              onOpenFilesDrawer={vi.fn()}
              session={{
                id: "sess_1",
                title: "测试工作流对话",
                project_id: null,
                created_at: "2026-12-29T00:00:00Z",
                updated_at: "2026-12-29T00:00:00Z",
                workflow: {
                  graph_id: "grd_1",
                  graph_version_id: "grv_pub_1",
                  slug: "plan_and_execute",
                  name: "计划执行工作流",
                },
              }}
              sessionId="sess_1"
            />
          </MemoryRouter>
        </TooltipProvider>
      </QueryClientProvider>,
    );

    expect(screen.getByLabelText("当前工作流：计划执行工作流")).toBeInTheDocument();
  });

  it("extractWorkflowNodeSteps aggregates node status and filters built-in nodes", () => {
    const events: RunEvent[] = [
      {
        id: "e0",
        run_id: "run_1",
        sequence: 1000000001,
        type: "node_started",
        payload: { node_id: "llm" },
        created_at: "",
      },
      {
        id: "e1",
        run_id: "run_1",
        sequence: 1000000002,
        type: "node_started",
        payload: { node_id: "planner" },
        created_at: "",
      },
      {
        id: "e2",
        run_id: "run_1",
        sequence: 1000000003,
        type: "node_completed",
        payload: { node_id: "planner" },
        created_at: "",
      },
      {
        id: "e3",
        run_id: "run_1",
        sequence: 1000000004,
        type: "node_interrupted",
        payload: { node_id: "plan_review" },
        created_at: "",
      },
    ];

    expect(extractWorkflowNodeSteps(events)).toEqual([
      { nodeId: "planner", status: "completed" },
      { nodeId: "plan_review", status: "interrupted" },
    ]);
  });

  it("ExecutionProgressAccordion renders compact workflow node bar", () => {
    const queryClient = new QueryClient();
    const run = {
      id: "run_1",
      session_id: "sess_1",
      status: "waiting_for_user_action",
      origin: "user",
      request_id: "req_1",
      created_at: "2026-12-29T00:00:00Z",
      updated_at: "2026-12-29T00:00:00Z",
    } as unknown as Run;

    render(
      <QueryClientProvider client={queryClient}>
        <ExecutionProgressAccordion
          run={run}
          runEvents={[
            {
              id: "e1",
              run_id: "run_1",
              sequence: 1000000001,
              type: "node_completed",
              payload: { node_id: "planner" },
              created_at: "",
            },
            {
              id: "e2",
              run_id: "run_1",
              sequence: 1000000002,
              type: "node_interrupted",
              payload: { node_id: "plan_review" },
              created_at: "",
            },
          ]}
          sessionId="sess_1"
          status="waiting_for_user_action"
          subagentTasks={[]}
        />
      </QueryClientProvider>,
    );

    expect(screen.getByLabelText("工作流节点进度")).toBeInTheDocument();
    expect(screen.getByText("planner")).toBeInTheDocument();
    expect(screen.getByText("plan_review")).toBeInTheDocument();
    expect(screen.getByText("· 待审阅")).toBeInTheDocument();
  });

  it("WorkflowSelectorPopover renders loading, error retry, empty and disabled states", () => {
    const refetch = vi.fn();
    mockUsePublishedWorkflows.mockReturnValue({
      data: undefined,
      isError: false,
      isLoading: true,
      refetch,
    });
    const queryClient = new QueryClient();
    const { rerender } = render(
      <QueryClientProvider client={queryClient}>
        <WorkflowSelectorPopover onChange={vi.fn()} value={null} />
      </QueryClientProvider>,
    );
    fireEvent.click(screen.getByRole("button", { name: "选择工作流：标准对话" }));
    expect(screen.getByText("正在加载工作流列表…")).toBeInTheDocument();

    mockUsePublishedWorkflows.mockReturnValue({
      data: undefined,
      isError: true,
      isLoading: false,
      refetch,
    });
    rerender(
      <QueryClientProvider client={queryClient}>
        <WorkflowSelectorPopover onChange={vi.fn()} value={null} />
      </QueryClientProvider>,
    );
    expect(screen.getByText("加载工作流列表失败")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "重试" }));
    expect(refetch).toHaveBeenCalledTimes(1);

    mockUsePublishedWorkflows.mockReturnValue({
      data: { items: [] },
      isError: false,
      isLoading: false,
      refetch,
    });
    rerender(
      <QueryClientProvider client={queryClient}>
        <WorkflowSelectorPopover onChange={vi.fn()} value={null} />
      </QueryClientProvider>,
    );
    expect(screen.getByText("暂无已发布的自定义工作流")).toBeInTheDocument();

    rerender(
      <QueryClientProvider client={queryClient}>
        <WorkflowSelectorPopover disabled onChange={vi.fn()} value={null} />
      </QueryClientProvider>,
    );
    expect(
      screen.getByRole("button", { name: "选择工作流：标准对话" }),
    ).toBeDisabled();
  });

  it("runStreamReducer tracks workflow node steps separately from bounded events", () => {
    let state: RunStreamState = {
      ...INITIAL_RUN_STREAM_STATE,
      runId: "run_1",
      events: Array.from({ length: MAX_RUN_STREAM_EVENTS }, (_, idx) => ({
        id: `ev_${idx + 1}`,
        run_id: "run_1",
        sequence: idx + 1,
        type: "started",
        payload: {},
        created_at: "",
      })),
    };

    state = runStreamReducer(state, {
      eventType: "node_started",
      nodeId: "llm",
      type: "workflow_node_event",
    });
    expect(state.workflowNodeSteps).toEqual([]);

    state = runStreamReducer(state, {
      eventType: "node_started",
      nodeId: "planner",
      type: "workflow_node_event",
    });
    state = runStreamReducer(state, {
      durationMs: 120,
      errorCode: "timeout",
      eventType: "node_failed",
      nodeId: "executor",
      type: "workflow_node_event",
    });
    expect(state.events).toHaveLength(MAX_RUN_STREAM_EVENTS);
    expect(state.events[0].id).toBe("ev_1");
    expect(state.workflowNodeSteps).toEqual([
      { durationMs: undefined, errorCode: undefined, nodeId: "planner", status: "running" },
      { durationMs: 120, errorCode: "timeout", nodeId: "executor", status: "failed" },
    ]);
  });

  it("ExecutionProgressAccordion renders running and failed workflowNodeSteps prop", () => {
    const queryClient = new QueryClient();
    const run = {
      id: "run_1",
      session_id: "sess_1",
      status: "running",
      origin: "user",
      request_id: "req_1",
      created_at: "2026-12-29T00:00:00Z",
      updated_at: "2026-12-29T00:00:00Z",
    } as unknown as Run;

    render(
      <QueryClientProvider client={queryClient}>
        <ExecutionProgressAccordion
          run={run}
          sessionId="sess_1"
          status="running"
          subagentTasks={[]}
          workflowNodeSteps={[
            { nodeId: "planner", status: "running" },
            { nodeId: "executor", status: "failed", errorCode: "timeout" },
          ]}
        />
      </QueryClientProvider>,
    );

    const badges = screen.getByLabelText("工作流节点进度");
    expect(badges.querySelector('[data-workflow-node-status="running"]')).toBeTruthy();
    expect(badges.querySelector('[data-workflow-node-status="failed"]')).toBeTruthy();
  });
});
