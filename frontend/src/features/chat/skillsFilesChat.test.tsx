import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";

import { makeSkill } from "../../test/adminFixtures";
import {
  FakeSseStream,
  createSseStreamResponse,
} from "../../test/fakeSseStream";
import {
  getRequestUrl,
  listResponse,
  makeMessage,
  makeRun,
  makeSession,
  makeSessionFile,
  PROJECT_A,
  TEST_USER,
} from "../../test/fixtures";
import { jsonResponse, renderApp } from "../../test/testUtils";
import type {
  Run,
  RunToolCallDetail,
  RunToolCallSummary,
} from "./model";

const SESSION = makeSession({
  id: "session-skills-files",
  title: "技能与文件会话",
});
const SKILL = makeSkill({
  description: "按销售明细生成报表。",
  enabled: true,
  id: "skill-sales",
  name: "销售报表",
});

function requestUrl(input: RequestInfo | URL): URL {
  return new URL(getRequestUrl(input), "http://localhost");
}

async function openSkillPicker(
  user: ReturnType<typeof userEvent.setup>,
) {
  const trigger = await screen.findByRole("button", { name: /本次技能/ });
  await user.click(trigger);
  return screen.getByRole("dialog", { name: "选择本次技能" });
}

async function selectSkill(
  user: ReturnType<typeof userEvent.setup>,
  name: string,
) {
  const dialog = await openSkillPicker(user);
  await user.click(
    within(dialog).getByRole("checkbox", {
      name: new RegExp(name),
    }),
  );
  await user.click(within(dialog).getByRole("button", { name: "完成" }));
}

interface SessionFetchOptions {
  onCreateSession?: () => Response;
  onUpload?: (file: File) => Response | Promise<Response>;
  onSubmit?: (
    body: Record<string, unknown>,
  ) => Response;
  onAnswer?: (
    body: Record<string, unknown>,
  ) => Response;
  runs: () => Run[];
  messages?: () => ReturnType<typeof makeMessage>[];
  files?: () => ReturnType<typeof makeSessionFile>[];
  toolCalls?: () => RunToolCallSummary[];
  toolCallDetail?: (callId: string) => RunToolCallDetail;
}

function installFetch(options: SessionFetchOptions) {
  const fetchMock = vi.fn(
    async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = requestUrl(input);
      const method = init?.method ?? "GET";
      if (url.pathname.endsWith("/auth/me")) {
        return jsonResponse(TEST_USER);
      }
      if (url.pathname === "/api/v1/projects" && method === "GET") {
        return jsonResponse(listResponse([PROJECT_A], 1, 100, 1));
      }
      if (
        url.pathname === `/api/v1/projects/${PROJECT_A.id}` &&
        method === "GET"
      ) {
        return jsonResponse(PROJECT_A);
      }
      if (url.pathname === "/api/v1/sessions" && method === "GET") {
        return jsonResponse(listResponse([], 1, 8, 0));
      }
      if (url.pathname === "/api/v1/sessions" && method === "POST") {
        return (
          options.onCreateSession?.() ?? jsonResponse(SESSION, 201)
        );
      }
      if (url.pathname === "/api/v1/skills" && method === "GET") {
        return jsonResponse({ items: [SKILL] });
      }
      if (
        url.pathname === `/api/v1/sessions/${SESSION.id}` &&
        method === "GET"
      ) {
        return jsonResponse(SESSION);
      }
      if (
        url.pathname === `/api/v1/sessions/${SESSION.id}/messages` &&
        method === "GET"
      ) {
        return jsonResponse({
          items: options.messages?.() ?? [],
          next_before_sequence: null,
        });
      }
      if (
        url.pathname === `/api/v1/sessions/${SESSION.id}/files` &&
        method === "GET"
      ) {
        return jsonResponse({
          items: options.files?.() ?? [],
          next_after_file_id: null,
        });
      }
      if (
        url.pathname === `/api/v1/sessions/${SESSION.id}/files` &&
        method === "POST"
      ) {
        const file = (init?.body as FormData).get("file") as File;
        return (
          options.onUpload?.(file) ??
          jsonResponse(
            makeSessionFile({
              filename: file.name,
              id: "file-uploaded",
              session_id: SESSION.id,
            }),
            201,
          )
        );
      }
      const downloadMatch = new RegExp(
        `^/api/v1/sessions/${SESSION.id}/files/([^/]+)/download$`,
      ).exec(url.pathname);
      if (downloadMatch && method === "GET") {
        return new Response("downloaded", {
          headers: {
            "Content-Disposition":
              'attachment; filename="report.xlsx"',
            "Content-Type":
              "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
          },
          status: 200,
        });
      }
      if (
        url.pathname === `/api/v1/sessions/${SESSION.id}/runs` &&
        method === "GET"
      ) {
        const items = options.runs();
        return jsonResponse({
          items: items.slice(0, 1),
          next_cursor: null,
        });
      }
      if (
        url.pathname === `/api/v1/sessions/${SESSION.id}/runs` &&
        method === "POST"
      ) {
        const body = JSON.parse(String(init?.body)) as Record<
          string,
          unknown
        >;
        return (
          options.onSubmit?.(body) ??
          jsonResponse(
            makeRun({
              id: "run-created",
              session_id: SESSION.id,
              status: "queued",
            }),
            201,
          )
        );
      }
      const runDetailMatch = new RegExp(
        `^/api/v1/sessions/${SESSION.id}/runs/([^/]+)$`,
      ).exec(url.pathname);
      if (runDetailMatch && method === "GET") {
        const runId = decodeURIComponent(runDetailMatch[1]);
        const run =
          options.runs().find((item) => item.id === runId) ??
          options.runs()[0];
        return run
          ? jsonResponse(run)
          : jsonResponse({ detail: "run_not_found" }, 404);
      }
      const answerMatch = new RegExp(
        `^/api/v1/sessions/${SESSION.id}/runs/([^/]+)/interactions/submit$`,
      ).exec(url.pathname);
      if (answerMatch && method === "POST") {
        const body = JSON.parse(String(init?.body)) as Record<
          string,
          unknown
        >;
        return options.onAnswer?.(body) ?? jsonResponse(options.runs()[0]);
      }
      const toolCallsMatch = new RegExp(
        `^/api/v1/sessions/${SESSION.id}/runs/([^/]+)/tool-calls$`,
      ).exec(url.pathname);
      if (toolCallsMatch && method === "GET") {
        return jsonResponse({
          items: options.toolCalls?.() ?? [],
          next_after_ordinal: null,
        });
      }
      const toolDetailMatch = new RegExp(
        `^/api/v1/sessions/${SESSION.id}/runs/([^/]+)/tool-calls/([^/]+)$`,
      ).exec(url.pathname);
      if (toolDetailMatch && method === "GET") {
        const callId = decodeURIComponent(toolDetailMatch[2]);
        const detail = options.toolCallDetail?.(callId);
        return detail
          ? jsonResponse(detail)
          : jsonResponse({ detail: "run_not_found" }, 404);
      }
      if (url.pathname.endsWith("/stream") && method === "GET") {
        return createSseStreamResponse(url.pathname, init);
      }
      throw new Error(`Unexpected request: ${method} ${url}`);
    },
  );
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

afterEach(() => {
  FakeSseStream.instances = [];
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe("聊天技能选择与会话文件", () => {
  it("新会话先上传文件，再提交技能 ID 与文件 ID", async () => {
    let submitBody: Record<string, unknown> | null = null;
    let uploadedFile: File | null = null;
    const fetchMock = installFetch({
      onCreateSession: () => jsonResponse(SESSION, 201),
      onUpload: (file) => {
        uploadedFile = file;
        return jsonResponse(
          makeSessionFile({
            filename: file.name,
            id: "file-new",
            session_id: SESSION.id,
          }),
          201,
        );
      },
      onSubmit: (body) => {
        submitBody = body;
        return jsonResponse(
          makeRun({
            id: "run-created",
            session_id: SESSION.id,
            status: "queued",
          }),
          201,
        );
      },
      runs: () => [],
    });
    const user = userEvent.setup();

    renderApp("/chat");

    await user.type(
      await screen.findByLabelText("对话草稿"),
      "生成本月销售报表",
    );
    await selectSkill(user, "销售报表");
    const file = new File(["month,amount\n11,42"], "sales.csv", {
      type: "text/csv",
    });
    await user.upload(screen.getByLabelText("选择任务文件"), file);
    await user.click(screen.getByRole("button", { name: "发送消息" }));

    await waitFor(() => expect(submitBody).not.toBeNull());
    expect(uploadedFile).toBe(file);
    expect(submitBody).toMatchObject({
      input_file_ids: ["file-new"],
      skill_ids: [SKILL.id],
      text: "生成本月销售报表",
    });
    expect(submitBody).toHaveProperty("request_id");
    // 文件上传必须带可安全重放的请求键，服务端据此防止网络重试产生重复文件。
    expect(
      fetchMock.mock.calls.some(
        ([input, init]) =>
          requestUrl(input).pathname ===
            `/api/v1/sessions/${SESSION.id}/files` &&
          init?.method === "POST" &&
          Boolean(new Headers(init.headers).get("Idempotency-Key")),
      ),
    ).toBe(true);
    await waitFor(() => {
      expect(screen.getByRole("heading", { name: "技能与文件会话" }))
        .toBeInTheDocument();
    });
  });

  it("会话附件上传进行中时明确禁用发送且不会创建 Run，上传完成后自动选中可发送", async () => {
    let resolveUpload: ((response: Response) => void) | undefined;
    const fetchMock = installFetch({
      onUpload: () =>
        new Promise<Response>((resolve) => {
          resolveUpload = resolve;
        }),
      runs: () => [],
    });
    const user = userEvent.setup();

    renderApp(`/chat/${SESSION.id}`);

    await user.type(
      await screen.findByLabelText("对话草稿"),
      "这份草稿需要一起提交",
    );
    await user.upload(
      screen.getByLabelText("选择会话文件"),
      new File(["draft"], "pending.txt", { type: "text/plain" }),
    );

    expect(
      await screen.findByText(/正在上传附件，完成后即可发送/),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "发送消息" }),
    ).toBeDisabled();
    expect(
      fetchMock.mock.calls.some(
        ([input, init]) =>
          requestUrl(input).pathname ===
            `/api/v1/sessions/${SESSION.id}/runs` &&
          init?.method === "POST",
      ),
    ).toBe(false);

    resolveUpload?.(
      jsonResponse(
        makeSessionFile({
          filename: "pending.txt",
          id: "file-pending-done",
          session_id: SESSION.id,
        }),
        201,
      ),
    );
    await waitFor(() =>
      expect(screen.getByRole("button", { name: "发送消息" })).toBeEnabled(),
    );
  });

  it("上传失败后进入已创建会话并保留文字、技能选择和待上传文件", async () => {
    installFetch({
      onCreateSession: () => jsonResponse(SESSION, 201),
      onUpload: () =>
        jsonResponse({ detail: "file_storage_unavailable" }, 503),
      runs: () => [],
    });
    const user = userEvent.setup();
    let submitCalls = 0;

    const fetchMock = vi.mocked(fetch);
    renderApp("/chat");

    await user.type(await screen.findByLabelText("对话草稿"), "保留这次任务");
    await selectSkill(user, "销售报表");
    const file = new File(["draft"], "draft.txt", {
      type: "text/plain",
    });
    await user.upload(screen.getByLabelText("选择任务文件"), file);
    await user.click(screen.getByRole("button", { name: "发送消息" }));

    expect(
      await screen.findByRole("heading", { name: "技能与文件会话" }),
    ).toBeInTheDocument();
    expect(await screen.findByLabelText("对话草稿")).toHaveValue(
      "保留这次任务",
    );
    expect(
      screen.getByRole("button", { name: /本次技能/ }),
    ).toHaveTextContent("销售报表");
    const skillDialog = await openSkillPicker(user);
    expect(
      within(skillDialog).getByRole("checkbox", { name: /销售报表/ }),
    ).toBeChecked();
    await user.click(
      within(skillDialog).getByRole("button", { name: "完成" }),
    );
    expect(screen.getByText("draft.txt")).toBeInTheDocument();
    await user.click(
      screen.getByRole("button", {
        name: "移除待上传文件：draft.txt",
      }),
    );
    await waitFor(() => {
      expect(screen.queryByText("draft.txt")).not.toBeInTheDocument();
    });
    submitCalls = fetchMock.mock.calls.filter(
      ([input, init]) =>
        requestUrl(input).pathname ===
          `/api/v1/sessions/${SESSION.id}/runs` &&
        init?.method === "POST",
    ).length;
    expect(submitCalls).toBe(0);
  });

  it("会话页直接提示不合规文件的校验错误", async () => {
    installFetch({
      runs: () => [],
    });
    const user = userEvent.setup();

    renderApp(`/chat/${SESSION.id}`);

    await user.upload(
      await screen.findByLabelText("选择会话文件"),
      new File([""], "empty.txt", { type: "text/plain" }),
    );

    expect(
      await screen.findByRole("alert"),
    ).toHaveTextContent("是空文件");
    expect(screen.queryByText("待上传 1 个文件")).not.toBeInTheDocument();
  });

  it("刷新后从服务端恢复多文件列表，并可把已发布产物引用到后续 Run", async () => {
    const completed = makeRun({
      id: "run-artifact-source",
      session_id: SESSION.id,
      status: "completed",
    });
    let submitBody: Record<string, unknown> | null = null;
    const artifact = makeSessionFile({
      filename: "report.xlsx",
      id: "file-refresh-artifact",
      label: "月度销售报表",
      session_id: SESSION.id,
      source: "artifact",
    });
    installFetch({
      files: () => [artifact],
      onSubmit: (body) => {
        submitBody = body;
        return jsonResponse(
          makeRun({
            id: "run-follow-up",
            session_id: SESSION.id,
            status: "queued",
          }),
          201,
        );
      },
      runs: () => [completed],
    });

    const firstUser = userEvent.setup();
    const firstView = renderApp(`/chat/${SESSION.id}`);
    await firstUser.click(
      await screen.findByRole("button", { name: "添加附件" }),
    );
    expect(
      await screen.findByRole("checkbox", { name: /月度销售报表/ }),
    ).toBeInTheDocument();
    firstView.unmount();

    // 模拟浏览器刷新：新的 QueryClient 只能从服务端文件列表恢复引用能力。
    installFetch({
      files: () => [artifact],
      onSubmit: (body) => {
        submitBody = body;
        return jsonResponse(
          makeRun({
            id: "run-follow-up",
            session_id: SESSION.id,
            status: "queued",
          }),
          201,
        );
      },
      runs: () => [completed],
    });
    const user = userEvent.setup();
    renderApp(`/chat/${SESSION.id}`);

    await user.click(await screen.findByRole("button", { name: "添加附件" }));
    await user.click(
      await screen.findByRole("checkbox", { name: /月度销售报表/ }),
    );
    await user.keyboard("{Escape}");
    await user.type(
      screen.getByLabelText("对话草稿"),
      "基于上次产物继续分析",
    );
    await user.click(
      screen.getByRole("button", { name: "发送消息" }),
    );

    await waitFor(() => expect(submitBody).not.toBeNull());
    expect(submitBody).toMatchObject({
      input_file_ids: [artifact.id],
      skill_ids: [],
      text: "基于上次产物继续分析",
    });
  });
});
