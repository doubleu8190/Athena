import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";

import {
  getRequestUrl,
  listResponse,
  makeMessage,
  makeRun,
  makeSession,
  PROJECT_A,
  TEST_USER,
} from "../../test/fixtures";
import { jsonResponse, renderApp } from "../../test/testUtils";
import type {
  ThreadBranchMessageItem,
  ThreadBranchSummary,
  ThreadForkRequest,
} from "./threadsApi";

const SESSION = makeSession({
  id: "session-branch-1",
  title: "多分支测试会话",
});

const THREAD_ID = "thr-branch-1";
const BRANCH_MAIN = "br-main";
const BRANCH_ALT = "br-alt";

function makeBranch(
  overrides: Partial<ThreadBranchSummary> & { id: string; name: string },
): ThreadBranchSummary {
  const { id, name, ...rest } = overrides;
  return {
    fork_checkpoint_id: null,
    created_at: "2026-12-27T10:00:00Z",
    created_from_branch_id: null,
    fork_after_sequence: null,
    fork_reason: "ROOT",
    head_checkpoint_id: "ckpt-2",
    id,
    is_active: false,
    name,
    status: "ACTIVE",
    thread_id: THREAD_ID,
    updated_at: "2026-12-27T10:00:00Z",
    ...rest,
  };
}

interface BranchFetchHarness {
  activeBranchId: string;
  activatedBranchIds: string[];
  branches: ThreadBranchSummary[];
  forkRequests: ThreadForkRequest[];
  fetchMock: ReturnType<typeof vi.fn>;
}

function installBranchFetchHarness(): BranchFetchHarness {
  const state: BranchFetchHarness = {
    activatedBranchIds: [],
    activeBranchId: BRANCH_MAIN,
    branches: [
      makeBranch({
        fork_reason: "ROOT",
        head_checkpoint_id: "ckpt-2",
        id: BRANCH_MAIN,
        is_active: true,
        name: "main",
      }),
      makeBranch({
        fork_checkpoint_id: "ckpt-1",
        created_from_branch_id: BRANCH_MAIN,
        fork_after_sequence: 1,
        fork_reason: "USER_EDIT",
        head_checkpoint_id: "ckpt-alt-1",
        id: BRANCH_ALT,
        is_active: false,
        name: "方案二",
      }),
    ],
    fetchMock: vi.fn(),
    forkRequests: [],
  };

  const mainMessages = [
    makeMessage({
      id: "msg-u1",
      parts: [{ text: "请给出方案一", type: "text" }],
      role: "user",
      run_id: "run-1",
      sequence: 1,
      session_id: SESSION.id,
    }),
    makeMessage({
      id: "msg-a1",
      parts: [{ text: "这是方案一的回答", type: "text" }],
      role: "assistant",
      run_id: "run-1",
      sequence: 2,
      session_id: SESSION.id,
    }),
  ];

  const altMessages = [
    makeMessage({
      id: "msg-u1",
      parts: [{ text: "请给出方案一", type: "text" }],
      role: "user",
      run_id: "run-1",
      sequence: 1,
      session_id: SESSION.id,
    }),
    makeMessage({
      id: "msg-a1-alt",
      parts: [{ text: "这是方案二的回答", type: "text" }],
      role: "assistant",
      run_id: "run-alt-1",
      sequence: 2,
      session_id: SESSION.id,
    }),
  ];

  const branchMessagesById: Record<string, ThreadBranchMessageItem[]> = {
    [BRANCH_MAIN]: [
      {
        branch_id: BRANCH_MAIN,
        checkpoint_id: "ckpt-1",
        completed_at: "2026-12-27T10:00:00Z",
        created_at: "2026-12-27T10:00:00Z",
        id: "msg-u1",
        metadata: {},
        parts: [{ text: "请给出方案一", type: "text" }],
        role: "user",
        run_id: "run-1",
        sequence: 1,
        sibling_branches: [
          {
            branch_id: BRANCH_MAIN,
            branch_name: "main",
            fork_reason: "ROOT",
            head_checkpoint_id: "ckpt-2",
            is_active: true,
          },
          {
            branch_id: BRANCH_ALT,
            branch_name: "方案二",
            fork_reason: "USER_EDIT",
            head_checkpoint_id: "ckpt-alt-1",
            is_active: false,
          },
        ],
        status: "COMPLETED",
        thread_id: THREAD_ID,
      },
      {
        branch_id: BRANCH_MAIN,
        checkpoint_id: "ckpt-2",
        completed_at: "2026-12-27T10:00:05Z",
        created_at: "2026-12-27T10:00:05Z",
        id: "msg-a1",
        metadata: {},
        parts: [{ text: "这是方案一的回答", type: "text" }],
        role: "assistant",
        run_id: "run-1",
        sequence: 2,
        sibling_branches: [],
        status: "COMPLETED",
        thread_id: THREAD_ID,
      },
    ],
    [BRANCH_ALT]: [
      {
        branch_id: BRANCH_ALT,
        checkpoint_id: "ckpt-1",
        completed_at: "2026-12-27T10:00:00Z",
        created_at: "2026-12-27T10:00:00Z",
        id: "msg-u1",
        metadata: {},
        parts: [{ text: "请给出方案一", type: "text" }],
        role: "user",
        run_id: "run-1",
        sequence: 1,
        sibling_branches: [
          {
            branch_id: BRANCH_MAIN,
            branch_name: "main",
            fork_reason: "ROOT",
            head_checkpoint_id: "ckpt-2",
            is_active: false,
          },
          {
            branch_id: BRANCH_ALT,
            branch_name: "方案二",
            fork_reason: "USER_EDIT",
            head_checkpoint_id: "ckpt-alt-1",
            is_active: true,
          },
        ],
        status: "COMPLETED",
        thread_id: THREAD_ID,
      },
      {
        branch_id: BRANCH_ALT,
        checkpoint_id: "ckpt-alt-1",
        completed_at: "2026-12-27T10:01:05Z",
        created_at: "2026-12-27T10:01:05Z",
        id: "msg-a1-alt",
        metadata: {},
        parts: [{ text: "这是方案二的回答", type: "text" }],
        role: "assistant",
        run_id: "run-alt-1",
        sequence: 2,
        sibling_branches: [],
        status: "COMPLETED",
        thread_id: THREAD_ID,
      },
    ],
  };

  const runsById = {
    "run-1": makeRun({
      id: "run-1",
      session_id: SESSION.id,
      status: "completed",
    }),
    "run-alt-1": makeRun({
      id: "run-alt-1",
      session_id: SESSION.id,
      status: "completed",
    }),
  };

  const syncActiveFlags = () => {
    state.branches = state.branches.map((branch) => ({
      ...branch,
      is_active: branch.id === state.activeBranchId,
    }));
  };

  state.fetchMock.mockImplementation(
    async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(getRequestUrl(input), "http://localhost");
      const method = init?.method ?? "GET";

      if (url.pathname.endsWith("/auth/me")) {
        return jsonResponse(TEST_USER);
      }
      if (url.pathname === "/api/v1/skills" && method === "GET") {
        return jsonResponse({ items: [] });
      }
      if (url.pathname === "/api/v1/projects") {
        return jsonResponse(listResponse([PROJECT_A], 1, 100, 1));
      }
      if (url.pathname === `/api/v1/projects/${PROJECT_A.id}`) {
        return jsonResponse(PROJECT_A);
      }
      if (url.pathname === "/api/v1/sessions" && method === "GET") {
        return jsonResponse(listResponse([SESSION], 1, 8, 1));
      }
      if (url.pathname === `/api/v1/sessions/${SESSION.id}` && method === "GET") {
        return jsonResponse(SESSION);
      }
      if (url.pathname === `/api/v1/sessions/${SESSION.id}/files` && method === "GET") {
        return jsonResponse(listResponse([], 1, 100, 0));
      }
      if (url.pathname === `/api/v1/sessions/${SESSION.id}/messages` && method === "GET") {
        const items = state.activeBranchId === BRANCH_MAIN ? mainMessages : altMessages;
        return jsonResponse({ items, next_before_sequence: null });
      }
      if (url.pathname === `/api/v1/sessions/${SESSION.id}/runs` && method === "GET") {
        const run = state.activeBranchId === BRANCH_MAIN ? runsById["run-1"] : runsById["run-alt-1"];
        return jsonResponse({ items: [run], next_cursor: null });
      }
      if (url.pathname.startsWith(`/api/v1/sessions/${SESSION.id}/runs/`) && method === "GET") {
        if (url.pathname.endsWith("/tool-calls")) {
          return jsonResponse({ items: [], next_after_ordinal: null });
        }
        const id = url.pathname.split("/").pop() ?? "";
        const found = runsById[id as keyof typeof runsById] ?? runsById["run-1"];
        return jsonResponse(found);
      }
      if (
        url.pathname === `/api/v1/threads/by-session/${SESSION.id}/branches` &&
        method === "GET"
      ) {
        return jsonResponse({
          active_branch_id: state.activeBranchId,
          branches: state.branches,
          thread_id: THREAD_ID,
        });
      }
      if (
        url.pathname.startsWith(`/api/v1/threads/${THREAD_ID}/branches/`) &&
        url.pathname.endsWith("/messages") &&
        method === "GET"
      ) {
        const parts = url.pathname.split("/");
        const branchId = parts[parts.length - 2];
        const msgs = (branchMessagesById[branchId] ?? []).map((msg) => ({
          ...msg,
          sibling_branches: msg.sibling_branches.map((sib) => ({
            ...sib,
            is_active: sib.branch_id === state.activeBranchId,
          })),
        }));
        return jsonResponse({
          active_branch_id: state.activeBranchId,
          branch_id: branchId,
          messages: msgs,
          thread_id: THREAD_ID,
        });
      }
      if (
        url.pathname.startsWith(`/api/v1/threads/${THREAD_ID}/branches/`) &&
        url.pathname.endsWith("/activate") &&
        method === "POST"
      ) {
        const parts = url.pathname.split("/");
        const branchId = parts[parts.length - 2];
        state.activeBranchId = branchId;
        state.activatedBranchIds.push(branchId);
        syncActiveFlags();
        return jsonResponse({
          active_branch_id: branchId,
          active_run_id: null,
          active_run_status: null,
          head_checkpoint_id:
            state.branches.find((b) => b.id === branchId)?.head_checkpoint_id ?? null,
          messages: branchMessagesById[branchId] ?? [],
          thread_id: THREAD_ID,
        });
      }
      if (url.pathname === `/api/v1/threads/${THREAD_ID}/fork` && method === "POST") {
        const body = JSON.parse(String(init?.body ?? "{}")) as ThreadForkRequest;
        state.forkRequests.push(body);
        const newBranchId = `br-fork-${state.forkRequests.length}`;
        const newBranch = makeBranch({
          fork_checkpoint_id: body.target_checkpoint_id ?? null,
          created_from_branch_id: body.source_branch_id ?? state.activeBranchId,
          fork_reason: body.fork_reason ?? "USER_EDIT",
          head_checkpoint_id: body.target_checkpoint_id ?? null,
          id: newBranchId,
          is_active: true,
          name: body.branch_name ?? `branch-${state.forkRequests.length}`,
        });
        state.branches.push(newBranch);
        branchMessagesById[newBranchId] = branchMessagesById[state.activeBranchId] ?? [];
        if (body.activate_branch !== false) {
          state.activeBranchId = newBranchId;
          syncActiveFlags();
        }
        return jsonResponse(
          {
            active_branch_id: state.activeBranchId,
            fork_checkpoint_id: body.target_checkpoint_id ?? null,
            branch_id: newBranchId,
            branch_name: newBranch.name,
            fork_after_sequence: 1,
            fork_reason: body.fork_reason ?? "USER_EDIT",
            head_checkpoint_id: body.target_checkpoint_id ?? null,
            run_id: body.resume_immediately ? "run-alt-1" : null,
            run_status: body.resume_immediately ? "QUEUED" : null,
            thread_id: THREAD_ID,
          },
          201,
        );
      }

      return jsonResponse({ detail: "unhandled" }, 404);
    },
  );

  vi.stubGlobal("fetch", state.fetchMock);
  return state;
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe("Session branching UI", () => {
  it("switches branches via dropdown menu and inline message BranchSwitcher", async () => {
    const user = userEvent.setup();
    const harness = installBranchFetchHarness();

    renderApp(`/chat/${SESSION.id}`);

    expect(await screen.findByText("这是方案一的回答")).toBeInTheDocument();

    const trigger = await screen.findByRole("button", { name: "选择会话分支" });
    await user.click(trigger);
    await user.click(await screen.findByRole("menuitem", { name: /方案二/ }));

    await waitFor(() => {
      expect(harness.activatedBranchIds).toContain(BRANCH_ALT);
    });
    expect(await screen.findByText("这是方案二的回答")).toBeInTheDocument();

    const userArticle = await screen.findByRole("article", {
      name: /你的消息，序号 1/,
    });
    const prevBtn = within(userArticle).getByRole("button", { name: "上一分支" });
    await user.click(prevBtn);

    await waitFor(() => {
      expect(harness.activatedBranchIds).toEqual([BRANCH_ALT, BRANCH_MAIN]);
    });
    expect(await screen.findByText("这是方案一的回答")).toBeInTheDocument();
  });

  it("creates a new branch from the top bar dialog with custom name", async () => {
    const user = userEvent.setup();
    const harness = installBranchFetchHarness();

    renderApp(`/chat/${SESSION.id}`);

    const newBranchBtn = await screen.findByRole("button", { name: "新建分支" });
    await user.click(newBranchBtn);

    const dialog = await screen.findByRole("dialog");
    const nameInput = within(dialog).getByLabelText("分支名称（可选）");
    await user.type(nameInput, "探索新方向");
    await user.click(within(dialog).getByRole("button", { name: "创建并切换" }));

    await waitFor(() => {
      expect(harness.forkRequests).toHaveLength(1);
    });
    expect(harness.forkRequests[0]).toMatchObject({
      activate_branch: true,
      branch_name: "探索新方向",
      fork_reason: "USER_EDIT",
      resume_immediately: false,
      source_branch_id: BRANCH_MAIN,
      target_checkpoint_id: "ckpt-2",
    });
  });

  it("creates a branch from an assistant message checkpoint", async () => {
    const user = userEvent.setup();
    const harness = installBranchFetchHarness();

    renderApp(`/chat/${SESSION.id}`);

    const assistantArticle = await screen.findByRole("article", {
      name: /Athena的消息，序号 2/,
    });
    const forkBtn = within(assistantArticle).getByRole("button", {
      name: "创建分支",
    });
    await user.click(forkBtn);

    const dialog = await screen.findByRole("dialog");
    expect(dialog).toHaveTextContent("将保留至第 2 条消息的历史记录");
    await user.click(within(dialog).getByRole("button", { name: "创建并切换" }));

    await waitFor(() => {
      expect(harness.forkRequests).toHaveLength(1);
    });
    expect(harness.forkRequests[0]).toMatchObject({
      activate_branch: true,
      fork_reason: "USER_EDIT",
      resume_immediately: false,
      target_checkpoint_id: "ckpt-2",
    });
  });

  it("edits a user message inline and forks with user_text payload", async () => {
    const user = userEvent.setup();
    const harness = installBranchFetchHarness();

    renderApp(`/chat/${SESSION.id}`);

    const userArticle = await screen.findByRole("article", {
      name: /你的消息，序号 1/,
    });
    const editBtn = within(userArticle).getByRole("button", { name: "编辑重发" });
    await user.click(editBtn);

    const textarea = await within(userArticle).findByRole("textbox", {
      name: "编辑消息并创建新分支",
    });
    await user.clear(textarea);
    await user.type(textarea, "改写后的提问");
    await user.click(
      within(userArticle).getByRole("button", { name: "保存并分叉发送" }),
    );

    await waitFor(() => {
      expect(harness.forkRequests).toHaveLength(1);
    });
    expect(harness.forkRequests[0]).toMatchObject({
      activate_branch: true,
      fork_reason: "USER_EDIT",
      new_user_input: { user_text: "改写后的提问" },
      resume_immediately: true,
      source_branch_id: BRANCH_MAIN,
      target_checkpoint_id: null,
    });
  });

  it("allows switching from a running branch to another branch and isolates requests by branch_id", async () => {
    const user = userEvent.setup();
    const messageBranchQueries: Array<string | null> = [];
    const runBranchQueries: Array<string | null> = [];
    const submittedBodies: Array<Record<string, unknown>> = [];
    const activeRunOnMain = makeRun({
      branch_id: BRANCH_MAIN,
      id: "run-main-running",
      session_id: SESSION.id,
      status: "running",
    });
    const completedRunOnAlt = makeRun({
      branch_id: BRANCH_ALT,
      id: "run-alt-done",
      session_id: SESSION.id,
      status: "completed",
    });

    const branches = [
      makeBranch({
        fork_reason: "ROOT",
        head_checkpoint_id: "ckpt-2",
        id: BRANCH_MAIN,
        is_active: true,
        name: "main",
      }),
      makeBranch({
        fork_checkpoint_id: "ckpt-1",
        created_from_branch_id: BRANCH_MAIN,
        fork_after_sequence: 1,
        fork_reason: "USER_EDIT",
        head_checkpoint_id: "ckpt-alt-1",
        id: BRANCH_ALT,
        is_active: false,
        name: "方案二",
      }),
    ];

    const sessionWithBranch = makeSession({
      active_branch_id: BRANCH_MAIN,
      id: SESSION.id,
      thread_id: THREAD_ID,
      title: "多分支并发测试会话",
    });

    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = new URL(getRequestUrl(input), "http://localhost");
        const method = init?.method ?? "GET";
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(TEST_USER);
        }
        if (url.pathname === "/api/v1/skills" && method === "GET") {
          return jsonResponse({ items: [] });
        }
        if (url.pathname === "/api/v1/projects") {
          return jsonResponse(listResponse([PROJECT_A], 1, 100, 1));
        }
        if (url.pathname === `/api/v1/projects/${PROJECT_A.id}`) {
          return jsonResponse(PROJECT_A);
        }
        if (url.pathname === "/api/v1/sessions" && method === "GET") {
          return jsonResponse(listResponse([sessionWithBranch], 1, 8, 1));
        }
        if (url.pathname === `/api/v1/sessions/${SESSION.id}` && method === "GET") {
          return jsonResponse(sessionWithBranch);
        }
        if (url.pathname === `/api/v1/sessions/${SESSION.id}/files` && method === "GET") {
          return jsonResponse(listResponse([], 1, 100, 0));
        }
        if (url.pathname === `/api/v1/sessions/${SESSION.id}/messages` && method === "GET") {
          const branchId = url.searchParams.get("branch_id");
          messageBranchQueries.push(branchId);
          return jsonResponse({
            items:
              branchId === BRANCH_ALT
                ? [
                    makeMessage({
                      id: "msg-alt-1",
                      parts: [{ text: "分支二独有历史", type: "text" }],
                      role: "assistant",
                      run_id: completedRunOnAlt.id,
                      sequence: 1,
                      session_id: SESSION.id,
                    }),
                  ]
                : [
                    makeMessage({
                      id: "msg-main-1",
                      parts: [{ text: "分支一运行中消息", type: "text" }],
                      role: "user",
                      run_id: activeRunOnMain.id,
                      sequence: 1,
                      session_id: SESSION.id,
                    }),
                  ],
            next_before_sequence: null,
          });
        }
        if (url.pathname === `/api/v1/sessions/${SESSION.id}/runs` && method === "GET") {
          const branchId = url.searchParams.get("branch_id");
          runBranchQueries.push(branchId);
          return jsonResponse({
            items: [branchId === BRANCH_ALT ? completedRunOnAlt : activeRunOnMain],
            next_cursor: null,
          });
        }
        if (url.pathname === `/api/v1/sessions/${SESSION.id}/runs` && method === "POST") {
          const body = JSON.parse(String(init?.body ?? "{}")) as Record<string, unknown>;
          submittedBodies.push(body);
          return jsonResponse(
            makeRun({
              branch_id: String(body.branch_id ?? BRANCH_ALT),
              id: "run-alt-new",
              session_id: SESSION.id,
              status: "queued",
            }),
            201,
          );
        }
        if (url.pathname.endsWith("/stream")) {
          return new Response("", {
            headers: { "Content-Type": "text/event-stream" },
            status: 200,
          });
        }
        if (url.pathname.startsWith(`/api/v1/sessions/${SESSION.id}/runs/`) && method === "GET") {
          if (url.pathname.endsWith("/tool-calls")) {
            return jsonResponse({ items: [], next_after_ordinal: null });
          }
          const id = url.pathname.split("/").pop() ?? "";
          if (id === completedRunOnAlt.id) {
            return jsonResponse(completedRunOnAlt);
          }
          return jsonResponse(activeRunOnMain);
        }
        if (
          url.pathname === `/api/v1/threads/by-session/${SESSION.id}/branches` &&
          method === "GET"
        ) {
          return jsonResponse({
            active_branch_id: BRANCH_MAIN,
            branches,
            thread_id: THREAD_ID,
          });
        }
        if (
          url.pathname.startsWith(`/api/v1/threads/${THREAD_ID}/branches/`) &&
          url.pathname.endsWith("/messages") &&
          method === "GET"
        ) {
          return jsonResponse({
            active_branch_id: BRANCH_MAIN,
            branch_id: url.pathname.split("/").slice(-2)[0],
            messages: [],
            thread_id: THREAD_ID,
          });
        }
        if (
          url.pathname.startsWith(`/api/v1/threads/${THREAD_ID}/branches/`) &&
          url.pathname.endsWith("/activate") &&
          method === "POST"
        ) {
          const targetBranchId = url.pathname.split("/").slice(-2)[0];
          return jsonResponse({
            active_branch_id: targetBranchId,
            active_run_id: null,
            active_run_status: null,
            head_checkpoint_id: "ckpt-alt-1",
            messages: [],
            thread_id: THREAD_ID,
          });
        }
        return jsonResponse({ items: [] });
      }),
    );

    renderApp(`/chat/${SESSION.id}`);

    await waitFor(() => {
      expect(screen.getByText("分支一运行中消息")).toBeInTheDocument();
    });
    await waitFor(() => {
      expect(messageBranchQueries).toContain(BRANCH_MAIN);
      expect(runBranchQueries).toContain(BRANCH_MAIN);
    });

    const branchTrigger = screen.getByRole("button", { name: "选择会话分支" });
    expect(branchTrigger).not.toBeDisabled();
    await user.click(branchTrigger);
    await user.click(await screen.findByRole("menuitem", { name: /方案二/ }));

    expect(await screen.findByText("分支二独有历史")).toBeInTheDocument();
    expect(messageBranchQueries).toContain(BRANCH_ALT);
    expect(runBranchQueries).toContain(BRANCH_ALT);

    const composer = screen.getByPlaceholderText(/继续提问/);
    await user.type(composer, "在分支二并发提问{Enter}");

    await waitFor(() => {
      expect(submittedBodies).toHaveLength(1);
    });
    expect(submittedBodies[0]?.branch_id).toBe(BRANCH_ALT);
  });
});
