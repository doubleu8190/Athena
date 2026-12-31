import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";

import {
  getRequestUrl,
  knowledgeListResponse,
  KNOWLEDGE_BASE_A,
  makeKnowledgeDocument,
  makeKnowledgeHit,
  makeKnowledgeVersion,
  makeSuperAdmin,
  TEST_USER,
} from "../../test/fixtures";
import { jsonResponse, renderApp } from "../../test/testUtils";

function requestUrl(input: RequestInfo | URL): URL {
  return new URL(getRequestUrl(input), "http://localhost");
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((resolvePromise, rejectPromise) => {
    resolve = resolvePromise;
    reject = rejectPromise;
  });
  return { promise, reject, resolve };
}

function createFetchMock(
  handler: (
    url: URL,
    init?: RequestInit,
  ) => Response | Promise<Response>,
) {
  return vi.fn(
    async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = requestUrl(input);
      if (url.pathname.endsWith("/auth/me")) {
        return jsonResponse(TEST_USER);
      }
      if (
        url.pathname === "/api/v1/knowledge-bases" &&
        (!init?.method || init.method === "GET")
      ) {
        const pageSize = Number(
          url.searchParams.get("page_size") ?? 20,
        );
        return jsonResponse(
          knowledgeListResponse([KNOWLEDGE_BASE_A], 1, pageSize),
        );
      }
      return handler(url, init);
    },
  );
}

describe("知识库文档状态", () => {
  it("从文档列表内联 latest_version 展示真实状态、片段数与处理中限制且不发 /versions N+1 请求", async () => {
    const readyDocument = makeKnowledgeDocument({
      active_version_id: "version-ready",
      id: "document-ready",
      latest_version: makeKnowledgeVersion({
        chunk_count: 12,
        document_id: "document-ready",
        id: "version-ready",
        status: "ready",
      }),
      title: "已就绪文档",
    });
    const pendingDocument = makeKnowledgeDocument({
      active_version_id: "version-old",
      id: "document-pending",
      latest_version: makeKnowledgeVersion({
        chunk_count: 0,
        completed_at: null,
        document_id: "document-pending",
        id: "version-queued",
        status: "queued",
      }),
      pending_version_id: "version-queued",
      title: "处理中文档",
    });
    const fetchMock = createFetchMock((url, init) => {
      if (url.pathname === `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}`) {
        return jsonResponse(KNOWLEDGE_BASE_A);
      }
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents`
      ) {
        return jsonResponse(
          knowledgeListResponse(
            [readyDocument, pendingDocument],
            1,
            10,
          ),
        );
      }
      throw new Error(
        `Unexpected request: ${init?.method ?? "GET"} ${url}`,
      );
    });
    vi.stubGlobal("fetch", fetchMock);

    renderApp(`/knowledge/${KNOWLEDGE_BASE_A.id}`);

    expect(
      await screen.findByRole("heading", {
        level: 1,
        name: KNOWLEDGE_BASE_A.name,
      }),
    ).toBeInTheDocument();
    expect(await screen.findByText("已就绪文档")).toBeInTheDocument();
    expect(await screen.findByText("处理中文档")).toBeInTheDocument();
    const docList = screen.getByRole("region", { name: "知识库文档列表" });
    expect(await within(docList).findByText("已就绪")).toBeInTheDocument();
    expect(within(docList).getByText("12 个检索片段")).toBeInTheDocument();
    expect(await within(docList).findByText("排队中")).toBeInTheDocument();
    expect(
      within(docList).getByText("当前仍使用上一已就绪版本。"),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("button", {
        name: "添加新版本：处理中文档",
      }),
    ).toBeDisabled();
    expect(screen.queryByText(/%/)).not.toBeInTheDocument();
  });

  it(
    "排队中的版本会在列表轮询后更新为真实就绪状态",
    async () => {
      let listCalls = 0;
      const baseDocument = makeKnowledgeDocument({
        active_version_id: "version-old",
        id: "document-polling",
        pending_version_id: "version-new",
        title: "轮询文档",
      });
      const fetchMock = createFetchMock((url, init) => {
        if (
          url.pathname ===
          `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}`
        ) {
          return jsonResponse(KNOWLEDGE_BASE_A);
        }
        if (
          url.pathname ===
          `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents`
        ) {
          listCalls += 1;
          const current =
            listCalls === 1
              ? {
                  ...baseDocument,
                  latest_version: makeKnowledgeVersion({
                    chunk_count: 0,
                    completed_at: null,
                    document_id: baseDocument.id,
                    id: "version-new",
                    status: "queued",
                  }),
                }
              : {
                  ...baseDocument,
                  active_version_id: "version-new",
                  latest_version: makeKnowledgeVersion({
                    chunk_count: 6,
                    document_id: baseDocument.id,
                    id: "version-new",
                    status: "ready",
                  }),
                  pending_version_id: null,
                };
          return jsonResponse(knowledgeListResponse([current], 1, 10));
        }
        throw new Error(
          `Unexpected request: ${init?.method ?? "GET"} ${url}`,
        );
      });
      vi.stubGlobal("fetch", fetchMock);

      renderApp(`/knowledge/${KNOWLEDGE_BASE_A.id}`);

      expect(await screen.findByText("排队中")).toBeInTheDocument();
      const docList = screen.getByRole("region", { name: "知识库文档列表" });
      await waitFor(
        () => {
          expect(within(docList).getByText("已就绪")).toBeInTheDocument();
          expect(within(docList).getByText("6 个检索片段")).toBeInTheDocument();
        },
        { timeout: 5_000 },
      );
      expect(listCalls).toBeGreaterThanOrEqual(2);
    },
    8_000,
  );

  it("失败的最新版本可重试并回到排队状态", async () => {
    let retried = false;
    const failedVersion = makeKnowledgeVersion({
      chunk_count: 0,
      completed_at: "2026-11-10T04:32:00Z",
      document_id: "document-failed",
      error_code: "knowledge_document_text_empty",
      id: "version-failed",
      status: "failed",
    });
    const document = makeKnowledgeDocument({
      active_version_id: null,
      id: "document-failed",
      latest_version: failedVersion,
      pending_version_id: null,
      title: "失败文档",
    });
    const fetchMock = createFetchMock((url, init) => {
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}`
      ) {
        return jsonResponse(KNOWLEDGE_BASE_A);
      }
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents`
      ) {
        return jsonResponse(
          knowledgeListResponse(
            [
              {
                ...document,
                latest_version: retried
                  ? { ...failedVersion, status: "queued" }
                  : failedVersion,
                pending_version_id: retried ? failedVersion.id : null,
              },
            ],
            1,
            10,
          ),
        );
      }
      if (
        url.pathname.endsWith(
          "/documents/document-failed/versions/version-failed/retry",
        ) &&
        init?.method === "POST"
      ) {
        retried = true;
        return jsonResponse(
          { ...failedVersion, status: "queued" },
          202,
        );
      }
      throw new Error(
        `Unexpected request: ${init?.method ?? "GET"} ${url}`,
      );
    });
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp(`/knowledge/${KNOWLEDGE_BASE_A.id}`);

    expect(await screen.findByText("处理失败")).toBeInTheDocument();
    expect(
      screen.getByText(/没有提取到可检索文本/),
    ).toBeInTheDocument();
    await user.click(
      screen.getByRole("button", { name: "重试失败版本" }),
    );

    expect(await screen.findByText("已重新排队")).toBeInTheDocument();
    expect(await screen.findByText("排队中")).toBeInTheDocument();
    expect(screen.getByText("处理完成后才可检索。")).toBeInTheDocument();
  });

  it(
    "列表返回 latest_version 摘要时渲染 5 篇文档仅发 1 次列表请求、0 次 /versions 请求，并在列表轮询与重试后刷新",
    async () => {
      let documentListCalls = 0;
      let versionCalls = 0;
      let retriedFailed = false;
      const docReady = makeKnowledgeDocument({
        active_version_id: "ver-ready",
        id: "doc-1",
        latest_version: makeKnowledgeVersion({
          chunk_count: 14,
          document_id: "doc-1",
          id: "ver-ready",
          status: "ready",
          warnings: ["ocr_fallback_used"],
        }),
        pending_version_id: null,
        title: "就绪文档 A",
      });
      const docQueued = makeKnowledgeDocument({
        active_version_id: "ver-q-old",
        id: "doc-2",
        latest_version: makeKnowledgeVersion({
          chunk_count: 0,
          completed_at: null,
          document_id: "doc-2",
          id: "ver-q-new",
          status: "queued",
        }),
        pending_version_id: "ver-q-new",
        title: "排队文档 B",
      });
      const docProcessing = makeKnowledgeDocument({
        active_version_id: null,
        id: "doc-3",
        latest_version: makeKnowledgeVersion({
          chunk_count: 0,
          completed_at: null,
          document_id: "doc-3",
          id: "ver-p-new",
          status: "processing",
        }),
        pending_version_id: "ver-p-new",
        title: "处理中文档 C",
      });
      const failedVersion = makeKnowledgeVersion({
        chunk_count: 0,
        completed_at: "2026-11-10T04:32:00Z",
        document_id: "doc-4",
        error_code: "knowledge_document_text_empty",
        id: "ver-failed",
        status: "failed",
      });
      const docFailed = makeKnowledgeDocument({
        active_version_id: null,
        id: "doc-4",
        latest_version: failedVersion,
        pending_version_id: null,
        title: "失败文档 D",
      });
      const docEmpty = makeKnowledgeDocument({
        active_version_id: null,
        id: "doc-5",
        latest_version: null,
        pending_version_id: null,
        title: "空版本文档 E",
      });

      const fetchMock = createFetchMock((url, init) => {
        if (
          url.pathname === `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}`
        ) {
          return jsonResponse(KNOWLEDGE_BASE_A);
        }
        if (
          url.pathname ===
          `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents`
        ) {
          documentListCalls += 1;
          const polledReady = documentListCalls >= 2;
          return jsonResponse(
            knowledgeListResponse(
              [
                docReady,
                polledReady
                  ? {
                      ...docQueued,
                      active_version_id: "ver-q-new",
                      latest_version: makeKnowledgeVersion({
                        chunk_count: 9,
                        document_id: "doc-2",
                        id: "ver-q-new",
                        status: "ready",
                      }),
                      pending_version_id: null,
                    }
                  : docQueued,
                polledReady
                  ? {
                      ...docProcessing,
                      active_version_id: "ver-p-new",
                      latest_version: makeKnowledgeVersion({
                        chunk_count: 5,
                        document_id: "doc-3",
                        id: "ver-p-new",
                        status: "ready",
                      }),
                      pending_version_id: null,
                    }
                  : docProcessing,
                retriedFailed
                  ? {
                      ...docFailed,
                      latest_version: {
                        ...failedVersion,
                        completed_at: null,
                        error_code: null,
                        status: "queued",
                      },
                      pending_version_id: failedVersion.id,
                    }
                  : docFailed,
                docEmpty,
              ],
              1,
              10,
            ),
          );
        }
        if (
          url.pathname.endsWith(
            "/documents/doc-4/versions/ver-failed/retry",
          ) &&
          init?.method === "POST"
        ) {
          retriedFailed = true;
          return jsonResponse({ ...failedVersion, status: "queued" }, 202);
        }
        if (url.pathname.includes("/versions")) {
          versionCalls += 1;
          return jsonResponse([docReady.latest_version!]);
        }
        throw new Error(
          `Unexpected request: ${init?.method ?? "GET"} ${url}`,
        );
      });
      vi.stubGlobal("fetch", fetchMock);
      const user = userEvent.setup();

      renderApp(`/knowledge/${KNOWLEDGE_BASE_A.id}`);

      expect(await screen.findByText("就绪文档 A")).toBeInTheDocument();
      expect(screen.getByText("排队文档 B")).toBeInTheDocument();
      expect(screen.getByText("处理中文档 C")).toBeInTheDocument();
      expect(screen.getByText("失败文档 D")).toBeInTheDocument();
      expect(screen.getByText("空版本文档 E")).toBeInTheDocument();

      // 首屏 5 篇文档全部由列表内联摘要渲染：仅 1 次列表请求、0 次 /versions 请求。
      expect(documentListCalls).toBe(1);
      expect(versionCalls).toBe(0);
      const docList = screen.getByRole("region", { name: "知识库文档列表" });
      expect(within(docList).getByText(/14 个检索片段/)).toBeInTheDocument();
      expect(within(docList).getByText(/1 条警告/)).toBeInTheDocument();
      expect(within(docList).getByText("排队中")).toBeInTheDocument();
      expect(within(docList).getByText("处理中")).toBeInTheDocument();
      expect(within(docList).getByText("处理失败")).toBeInTheDocument();
      expect(
        within(docList).getByText("后端未返回版本记录。"),
      ).toBeInTheDocument();

      // 列表自动轮询在 3 秒后将排队/处理中文档更新为就绪态，期间仍保持 0 次 /versions 请求。
      await waitFor(
        () => {
          expect(screen.getByText("9 个检索片段")).toBeInTheDocument();
          expect(screen.getByText("5 个检索片段")).toBeInTheDocument();
        },
        { timeout: 5_000 },
      );
      expect(versionCalls).toBe(0);

      // 失败行点击重试后通过列表失效刷新状态。
      await user.click(
        screen.getByRole("button", { name: "重试失败版本" }),
      );
      expect(await screen.findByText("已重新排队")).toBeInTheDocument();
      await waitFor(() => {
        expect(screen.getByText("排队中")).toBeInTheDocument();
      });
      expect(versionCalls).toBe(0);

      // 显式打开「版本历史」弹窗时才按需拉取完整版本列表。
      await user.click(
        screen.getByRole("button", { name: "版本历史：就绪文档 A" }),
      );
      expect(
        await screen.findByRole("dialog", { name: "版本历史" }),
      ).toBeInTheDocument();
      await waitFor(() => expect(versionCalls).toBe(1));
    },
    10_000,
  );
});

describe("知识库版本替换", () => {
  it(
    "文本替换成功会刷新文档列表并轮询新状态",
    async () => {
      let replaced = false;
      let replacementListCalls = 0;
      const document = makeKnowledgeDocument({
        active_version_id: "version-old",
        id: "document-text-replace",
        pending_version_id: null,
        title: "待替换文档",
      });
      const oldVersion = makeKnowledgeVersion({
        chunk_count: 3,
        document_id: document.id,
        id: "version-old",
        status: "ready",
      });
      const fetchMock = createFetchMock((url, init) => {
        if (
          url.pathname ===
          `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}`
        ) {
          return jsonResponse(KNOWLEDGE_BASE_A);
        }
        if (
          url.pathname ===
          `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents`
        ) {
          if (!replaced) {
            return jsonResponse(
              knowledgeListResponse(
                [{ ...document, latest_version: oldVersion }],
                1,
                10,
              ),
            );
          }
          replacementListCalls += 1;
          if (replacementListCalls === 1) {
            return jsonResponse(
              knowledgeListResponse(
                [
                  {
                    ...document,
                    active_version_id: "version-old",
                    latest_version: makeKnowledgeVersion({
                      chunk_count: 0,
                      completed_at: null,
                      document_id: document.id,
                      id: "version-new",
                      status: "queued",
                    }),
                    pending_version_id: "version-new",
                  },
                ],
                1,
                10,
              ),
            );
          }
          if (replacementListCalls === 2) {
            return jsonResponse(
              knowledgeListResponse(
                [
                  {
                    ...document,
                    active_version_id: "version-old",
                    latest_version: makeKnowledgeVersion({
                      chunk_count: 0,
                      completed_at: null,
                      document_id: document.id,
                      id: "version-new",
                      status: "processing",
                    }),
                    pending_version_id: "version-new",
                  },
                ],
                1,
                10,
              ),
            );
          }
          return jsonResponse(
            knowledgeListResponse(
              [
                {
                  ...document,
                  active_version_id: "version-new",
                  latest_version: makeKnowledgeVersion({
                    chunk_count: 8,
                    document_id: document.id,
                    id: "version-new",
                    status: "ready",
                  }),
                  pending_version_id: null,
                },
              ],
              1,
              10,
            ),
          );
        }
        if (
          url.pathname.endsWith(
            `/documents/${document.id}/versions/text`,
          ) &&
          init?.method === "POST"
        ) {
          replaced = true;
          return jsonResponse(
            {
              document_id: document.id,
              status: "queued",
              status_url: "/status",
              version_id: "version-new",
            },
            202,
          );
        }
        throw new Error(
          `Unexpected request: ${init?.method ?? "GET"} ${url}`,
        );
      });
      vi.stubGlobal("fetch", fetchMock);
      const user = userEvent.setup();

      renderApp(`/knowledge/${KNOWLEDGE_BASE_A.id}`);

      expect(await screen.findByText("3 个检索片段")).toBeInTheDocument();
      await user.click(
        screen.getByRole("button", {
          name: "添加新版本：待替换文档",
        }),
      );
      const dialog = screen.getByRole("dialog", {
        name: "添加文档新版本",
      });
      await user.click(
        within(dialog).getByRole("button", { name: "粘贴文本" }),
      );
      await user.type(
        within(dialog).getByLabelText("文本内容"),
        "这是新的版本正文。",
      );
      await user.click(
        within(dialog).getByRole("button", {
          name: "提交新版本",
        }),
      );

      const docList = screen.getByRole("region", { name: "知识库文档列表" });
      expect(
        await within(docList).findByText("排队中", {}, { timeout: 2_000 }),
      ).toBeInTheDocument();
      expect(
        await within(docList).findByText("处理中", {}, { timeout: 5_000 }),
      ).toBeInTheDocument();
      expect(
        await within(docList).findByText(
          "8 个检索片段",
          {},
          { timeout: 5_000 },
        ),
      ).toBeInTheDocument();

      const replaceCall = fetchMock.mock.calls.find(
        ([input, init]) =>
          requestUrl(input).pathname.endsWith(
            `/documents/${document.id}/versions/text`,
          ) && init?.method === "POST",
      );
      expect(JSON.parse(String(replaceCall?.[1]?.body))).toEqual({
        text: "这是新的版本正文。",
        title: "待替换文档",
      });
      expect(replacementListCalls).toBeGreaterThanOrEqual(3);
    },
    15_000,
  );

  it(
    "文件替换失败后会刷新为新版本失败状态并保留旧活动版本说明",
    async () => {
      let replaced = false;
      let replacementListCalls = 0;
      const document = makeKnowledgeDocument({
        active_version_id: "version-old",
        id: "document-file-replace",
        pending_version_id: null,
        title: "待替换文件文档",
      });
      const oldVersion = makeKnowledgeVersion({
        chunk_count: 0,
        completed_at: "2026-11-10T04:32:00Z",
        document_id: document.id,
        error_code: "knowledge_parser_transient",
        id: "version-old",
        status: "failed",
      });
      const fetchMock = createFetchMock((url, init) => {
        if (
          url.pathname ===
          `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}`
        ) {
          return jsonResponse(KNOWLEDGE_BASE_A);
        }
        if (
          url.pathname ===
          `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents`
        ) {
          if (!replaced) {
            return jsonResponse(
              knowledgeListResponse(
                [{ ...document, latest_version: oldVersion }],
                1,
                10,
              ),
            );
          }
          replacementListCalls += 1;
          if (replacementListCalls === 1) {
            return jsonResponse(
              knowledgeListResponse(
                [
                  {
                    ...document,
                    latest_version: makeKnowledgeVersion({
                      chunk_count: 0,
                      completed_at: null,
                      document_id: document.id,
                      id: "version-new",
                      status: "processing",
                    }),
                    pending_version_id: "version-new",
                  },
                ],
                1,
                10,
              ),
            );
          }
          return jsonResponse(
            knowledgeListResponse(
              [
                {
                  ...document,
                  latest_version: makeKnowledgeVersion({
                    chunk_count: 0,
                    completed_at: "2026-11-10T04:35:00Z",
                    document_id: document.id,
                    error_code: "knowledge_document_text_empty",
                    id: "version-new",
                    status: "failed",
                  }),
                  pending_version_id: null,
                },
              ],
              1,
              10,
            ),
          );
        }
        if (
          url.pathname.endsWith(
            `/documents/${document.id}/versions/upload`,
          ) &&
          init?.method === "POST"
        ) {
          replaced = true;
          return jsonResponse(
            {
              document_id: document.id,
              status: "queued",
              status_url: "/status",
              version_id: "version-new",
            },
            202,
          );
        }
        throw new Error(
          `Unexpected request: ${init?.method ?? "GET"} ${url}`,
        );
      });
      vi.stubGlobal("fetch", fetchMock);
      const user = userEvent.setup();

      renderApp(`/knowledge/${KNOWLEDGE_BASE_A.id}`);

      expect(
        await screen.findByText(/解析服务暂时不可用/),
      ).toBeInTheDocument();
      await user.click(
        screen.getByRole("button", {
          name: "添加新版本：待替换文件文档",
        }),
      );
      const dialog = screen.getByRole("dialog", {
        name: "添加文档新版本",
      });
      await user.upload(
        within(dialog).getByLabelText("新版本文件"),
        new File(["真实内容"], "修订版.txt", { type: "text/plain" }),
      );
      await user.click(
        within(dialog).getByRole("button", {
          name: "提交新版本",
        }),
      );

      const docList = screen.getByRole("region", { name: "知识库文档列表" });
      expect(
        await within(docList).findByText("处理中", {}, { timeout: 2_000 }),
      ).toBeInTheDocument();
      expect(
        await within(docList).findByText(
          /没有提取到可检索文本/,
          {},
          { timeout: 5_000 },
        ),
      ).toBeInTheDocument();
      expect(
        screen.getByText(/当前检索仍使用上一已就绪版本/),
      ).toBeInTheDocument();
      expect(replacementListCalls).toBeGreaterThanOrEqual(2);
    },
    10_000,
  );
});

describe("知识库资料导入", () => {
  it("文本导入网络失败后保留表单并复用同一幂等键", async () => {
    let posted = false;
    let postAttempts = 0;
    const firstAttempt = deferred<Response>();
    const document = makeKnowledgeDocument({
      active_version_id: null,
      id: "document-new",
      pending_version_id: "version-new",
      title: "访谈摘要",
    });
    const fetchMock = createFetchMock((url, init) => {
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}`
      ) {
        return jsonResponse(KNOWLEDGE_BASE_A);
      }
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents`
      ) {
        return jsonResponse(
          knowledgeListResponse(posted ? [document] : [], 1, 10),
        );
      }
      if (
        url.pathname ===
          `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents/text` &&
        init?.method === "POST"
      ) {
        postAttempts += 1;
        if (postAttempts === 1) {
          return firstAttempt.promise;
        }
        posted = true;
        return jsonResponse(
          {
            document_id: document.id,
            status: "queued",
            status_url: "/status",
            version_id: "version-new",
          },
          202,
        );
      }
      if (url.pathname.endsWith("/documents/document-new/versions")) {
        return jsonResponse([
          makeKnowledgeVersion({
            chunk_count: 0,
            completed_at: null,
            document_id: document.id,
            id: "version-new",
            status: "queued",
          }),
        ]);
      }
      throw new Error(
        `Unexpected request: ${init?.method ?? "GET"} ${url}`,
      );
    });
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp(`/knowledge/${KNOWLEDGE_BASE_A.id}`);
    await screen.findByRole("heading", {
      level: 1,
      name: KNOWLEDGE_BASE_A.name,
    });
    const main = screen.getByRole("main");
    const addButtons = await within(main).findAllByRole("button", {
      name: "添加资料",
    });
    await user.click(addButtons[0]);
    const dialog = screen.getByRole("dialog", { name: "添加资料" });
    await user.click(
      within(dialog).getByRole("button", { name: "粘贴文本" }),
    );
    await user.type(
      within(dialog).getByLabelText("文档标题"),
      "访谈摘要",
    );
    await user.type(
      within(dialog).getByLabelText("文本内容"),
      "这是真实访谈文本。",
    );
    await user.click(
      within(dialog).getByRole("button", { name: "添加资料" }),
    );

    await waitFor(() => expect(postAttempts).toBe(1));
    expect(
      within(dialog).getByLabelText("文档标题"),
    ).toBeDisabled();
    expect(
      within(dialog).getByLabelText("文本内容"),
    ).toBeDisabled();
    expect(
      within(dialog).getByRole("button", { name: "上传文件" }),
    ).toBeDisabled();
    expect(
      within(dialog).getByRole("button", { name: "粘贴文本" }),
    ).toBeDisabled();
    expect(
      within(dialog).getByRole("button", { name: "取消" }),
    ).toBeDisabled();
    expect(
      within(dialog).getByRole("button", { name: "正在提交资料…" }),
    ).toBeDisabled();

    firstAttempt.reject(new TypeError("Failed to fetch"));
    expect(
      await within(dialog).findByText(/无法连接服务器/),
    ).toBeInTheDocument();
    expect(
      within(dialog).getByLabelText("文本内容"),
    ).toHaveValue("这是真实访谈文本。");
    expect(
      within(dialog).getByLabelText("文本内容"),
    ).toBeEnabled();
    await user.click(
      within(dialog).getByRole("button", { name: "添加资料" }),
    );

    expect(await screen.findByText("访谈摘要")).toBeInTheDocument();
    expect(
      screen.queryByRole("dialog", { name: "添加资料" }),
    ).not.toBeInTheDocument();
    const postCalls = fetchMock.mock.calls.filter(
      ([input, init]) =>
        requestUrl(input).pathname.endsWith("/documents/text") &&
        init?.method === "POST",
    );
    expect(postCalls).toHaveLength(2);
    const firstHeaders = new Headers(postCalls[0][1]?.headers);
    const secondHeaders = new Headers(postCalls[1][1]?.headers);
    expect(firstHeaders.get("Idempotency-Key")).toBeTruthy();
    expect(secondHeaders.get("Idempotency-Key")).toBe(
      firstHeaders.get("Idempotency-Key"),
    );
    expect(JSON.parse(String(postCalls[1][1]?.body))).toEqual({
      text: "这是真实访谈文本。",
      title: "访谈摘要",
    });
  });

  it("文件上传使用 FormData 且保留幂等键", async () => {
    const readyDocument = makeKnowledgeDocument({
      id: "document-ready",
      title: "现有文档",
    });
    let uploaded = false;
    const uploadResponse = deferred<Response>();
    const fetchMock = createFetchMock((url, init) => {
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}`
      ) {
        return jsonResponse(KNOWLEDGE_BASE_A);
      }
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents`
      ) {
        return jsonResponse(
          knowledgeListResponse([readyDocument], 1, 10),
        );
      }
      if (url.pathname.endsWith("/documents/document-ready/versions")) {
        return jsonResponse([
          makeKnowledgeVersion({
            document_id: readyDocument.id,
            id: "version-1",
          }),
        ]);
      }
      if (
        url.pathname.endsWith("/documents/upload") &&
        init?.method === "POST"
      ) {
        uploaded = true;
        return uploadResponse.promise;
      }
      throw new Error(
        `Unexpected request: ${init?.method ?? "GET"} ${url}`,
      );
    });
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp(`/knowledge/${KNOWLEDGE_BASE_A.id}`);
    await screen.findByRole("heading", {
      level: 1,
      name: KNOWLEDGE_BASE_A.name,
    });
    const main = screen.getByRole("main");
    const addButton = await within(main).findByRole("button", {
      name: "添加资料",
    });
    await user.click(addButton);
    const dialog = screen.getByRole("dialog", { name: "添加资料" });
    const titleInput = within(dialog).getByLabelText("文档标题");
    await user.clear(titleInput);
    await user.type(titleInput, "上传文档");
    await user.upload(
      within(dialog).getByLabelText("文件"),
      new File(["真实内容"], "访谈.txt", { type: "text/plain" }),
    );
    await user.click(
      within(dialog).getByRole("button", { name: "添加资料" }),
    );

    await waitFor(() => expect(uploaded).toBe(true));
    expect(
      within(dialog).getByLabelText("文档标题"),
    ).toBeDisabled();
    expect(within(dialog).getByLabelText("文件")).toBeDisabled();
    expect(
      within(dialog).getByRole("button", { name: "上传文件" }),
    ).toBeDisabled();
    expect(
      within(dialog).getByRole("button", { name: "粘贴文本" }),
    ).toBeDisabled();
    expect(
      within(dialog).getByRole("button", { name: "取消" }),
    ).toBeDisabled();
    expect(
      within(dialog).getByRole("button", { name: "正在提交资料…" }),
    ).toBeDisabled();
    const uploadCall = fetchMock.mock.calls.find(
      ([input, init]) =>
        requestUrl(input).pathname.endsWith("/documents/upload") &&
        init?.method === "POST",
    );
    const headers = new Headers(uploadCall?.[1]?.headers);
    const body = uploadCall?.[1]?.body as FormData;
    expect(headers.get("Idempotency-Key")).toBeTruthy();
    expect(headers.has("Content-Type")).toBe(false);
    expect(body.get("title")).toBe("上传文档");
    expect((body.get("file") as File).name).toBe("访谈.txt");
    uploadResponse.resolve(
      jsonResponse(
        {
          document_id: "document-uploaded",
          status: "queued",
          status_url: "/status",
          version_id: "version-uploaded",
        },
        202,
      ),
    );
    await waitFor(() => {
      expect(
        screen.queryByRole("dialog", { name: "添加资料" }),
      ).not.toBeInTheDocument();
    });
  });
});

describe("知识库检索", () => {
  it("展示真实命中、降级原因和来源片段详情", async () => {
    const hit = makeKnowledgeHit({
      chunk_id: "chunk-pdf",
      text: "这是来自 PDF 第三页的真实片段。",
    });
    const fetchMock = createFetchMock((url, init) => {
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}`
      ) {
        return jsonResponse(KNOWLEDGE_BASE_A);
      }
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents`
      ) {
        return jsonResponse(knowledgeListResponse([], 1, 10));
      }
      if (
        url.pathname ===
          `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/search` &&
        init?.method === "POST"
      ) {
        return jsonResponse({
          channels: ["keyword", "semantic"],
          degraded_reasons: ["semantic_search_unavailable"],
          hits: [hit],
        });
      }
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/chunks/${hit.chunk_id}`
      ) {
        return jsonResponse(hit);
      }
      throw new Error(
        `Unexpected request: ${init?.method ?? "GET"} ${url}`,
      );
    });
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp(`/knowledge/${KNOWLEDGE_BASE_A.id}`);
    await screen.findByRole("heading", {
      level: 1,
      name: KNOWLEDGE_BASE_A.name,
    });
    await user.click(
      screen.getByRole("button", { name: "检索测试" }),
    );
    const dialog = screen.getByRole("dialog", { name: "检索测试" });
    await user.type(
      within(dialog).getByLabelText("检索内容"),
      "市场 判断",
    );
    await user.click(
      within(dialog).getByRole("button", { name: "开始检索" }),
    );

    expect(
      await within(dialog).findByText("1 个命中片段"),
    ).toBeInTheDocument();
    expect(
      within(dialog).getByText(
        "检索已降级：语义检索暂不可用",
      ),
    ).toBeInTheDocument();
    expect(
      within(dialog).getByText("关键词 + 语义 · PDF 第 3 页"),
    ).toBeInTheDocument();
    expect(
      within(dialog).getByText("这是来自 PDF 第三页的真实片段。"),
    ).toBeInTheDocument();

    await user.click(
      within(dialog).getByRole("button", { name: "查看片段" }),
    );
    const chunkDialog = screen.getByRole("dialog", {
      name: "来源片段",
    });
    expect(
      await within(chunkDialog).findByText(
        "这是来自 PDF 第三页的真实片段。",
      ),
    ).toBeInTheDocument();
  });

  it("检索服务 503 时显示稳定错误提示", async () => {
    const fetchMock = createFetchMock((url, init) => {
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}`
      ) {
        return jsonResponse(KNOWLEDGE_BASE_A);
      }
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents`
      ) {
        return jsonResponse(knowledgeListResponse([], 1, 10));
      }
      if (
        url.pathname ===
          `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/search` &&
        init?.method === "POST"
      ) {
        return jsonResponse(
          { detail: "knowledge_search_unavailable" },
          503,
        );
      }
      throw new Error(
        `Unexpected request: ${init?.method ?? "GET"} ${url}`,
      );
    });
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp(`/knowledge/${KNOWLEDGE_BASE_A.id}`);
    await screen.findByRole("heading", {
      level: 1,
      name: KNOWLEDGE_BASE_A.name,
    });
    await user.click(
      screen.getByRole("button", { name: "检索测试" }),
    );
    const dialog = screen.getByRole("dialog", { name: "检索测试" });
    await user.type(
      within(dialog).getByLabelText("检索内容"),
      "检索",
    );
    await user.click(
      within(dialog).getByRole("button", { name: "开始检索" }),
    );

    expect(
      await within(dialog).findByText(
        "检索服务暂时不可用，请稍后重试。",
      ),
    ).toBeInTheDocument();
  });

  it("普通员工访问只读全公司知识库详情时隐藏全部写按钮，保留检索测试与版本历史查看；404 显示新无权文案", async () => {
    const companyBase = {
      ...KNOWLEDGE_BASE_A,
      id: "kb-company-readonly",
      name: "全公司规章库",
      owner_department_id: null,
      visibility_scope: "company" as const,
    };
    const failedDoc = makeKnowledgeDocument({
      active_version_id: null,
      id: "doc-readonly-failed",
      knowledge_base_id: companyBase.id,
      latest_version: makeKnowledgeVersion({
        chunk_count: 0,
        document_id: "doc-readonly-failed",
        error_code: "knowledge_document_text_empty",
        id: "ver-failed-1",
        status: "failed",
      }),
      pending_version_id: null,
      title: "只读失败文档",
    });

    const fetchMock = createFetchMock((url, init) => {
      if (url.pathname === `/api/v1/knowledge-bases/${companyBase.id}`) {
        return jsonResponse(companyBase);
      }
      if (
        url.pathname === `/api/v1/knowledge-bases/${companyBase.id}/documents`
      ) {
        return jsonResponse(knowledgeListResponse([failedDoc], 1, 10));
      }
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${companyBase.id}/documents/${failedDoc.id}/versions`
      ) {
        return jsonResponse([failedDoc.latest_version!]);
      }
      if (url.pathname === "/api/v1/knowledge-bases/no-access") {
        return jsonResponse({ detail: "knowledge_base_not_found" }, 404);
      }
      throw new Error(`Unexpected request: ${init?.method ?? "GET"} ${url}`);
    });
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    const view = renderApp(`/knowledge/${companyBase.id}`);

    expect(
      await screen.findByRole("heading", { level: 1, name: "全公司规章库" }),
    ).toBeInTheDocument();
    expect(screen.getByText("全公司")).toBeInTheDocument();
    expect(screen.getByText("只读")).toBeInTheDocument();
    // 保留检索测试与版本历史。
    expect(screen.getByRole("button", { name: "检索测试" })).toBeInTheDocument();
    const versionHistoryButton = await screen.findByRole("button", {
      name: "版本历史：只读失败文档",
    });
    expect(versionHistoryButton).toBeInTheDocument();
    // 隐藏所有写操作按钮。
    expect(screen.queryByRole("button", { name: "编辑" })).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "添加资料" }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "删除知识库" }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /重命名文档/ }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /添加新版本/ }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /删除文档/ }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "重试失败版本" }),
    ).not.toBeInTheDocument();

    // 打开只读知识库的「版本历史」弹窗：可查看失败版本记录与来源下载，但绝不渲染「重试此版本」写操作按钮。
    await user.click(versionHistoryButton);
    const historyDialog = await screen.findByRole("dialog", {
      name: "版本历史",
    });
    expect(
      await within(historyDialog).findByText(/没有提取到可检索文本/),
    ).toBeInTheDocument();
    expect(
      within(historyDialog).queryByRole("button", { name: "重试此版本" }),
    ).not.toBeInTheDocument();
    await user.click(
      within(historyDialog).getByRole("button", { name: "关闭" }),
    );

    // 404 / 跨部门无权访问展示新文案。
    view.navigateTo("/knowledge/no-access");
    expect(
      await screen.findByText("该知识库不存在、已删除，或你当前无权访问。"),
    ).toBeInTheDocument();
  });

  it("知识库文本导入支持双栏 Markdown 实时预览与一键导入 .md 自动回填标题和正文", async () => {
    const fetchMock = createFetchMock((url, init) => {
      if (url.pathname === `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}`) {
        return jsonResponse(KNOWLEDGE_BASE_A);
      }
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents`
      ) {
        return jsonResponse(knowledgeListResponse([], 1, 10));
      }
      throw new Error(
        `Unexpected request: ${init?.method ?? "GET"} ${url}`,
      );
    });
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp(`/knowledge/${KNOWLEDGE_BASE_A.id}`);
    await screen.findByRole("heading", {
      level: 1,
      name: KNOWLEDGE_BASE_A.name,
    });
    const addButtons = await within(screen.getByRole("main")).findAllByRole(
      "button",
      { name: "添加资料" },
    );
    await user.click(addButtons[0]);
    const dialog = screen.getByRole("dialog", { name: "添加资料" });
    await user.click(within(dialog).getByRole("button", { name: "粘贴文本" }));

    const mdFile = new File(["# 差旅报销规范\n\n- 保留电子发票"], "差旅规范.md", {
      type: "text/markdown",
    });
    fireEvent.change(within(dialog).getByLabelText("导入 .md"), {
      target: { files: [mdFile] },
    });

    await waitFor(() =>
      expect(within(dialog).getByLabelText("文档标题")).toHaveValue("差旅规范"),
    );
    expect(within(dialog).getByLabelText("文本内容")).toHaveValue(
      "# 差旅报销规范\n\n- 保留电子发票",
    );
    // 在 jsdom 默认 matchMedia(false) 下验证窄屏「预览」Tab 切换并实时安全渲染 Markdown。
    await user.click(within(dialog).getByRole("tab", { name: "预览" }));
    const preview = within(dialog).getByTestId("markdown-split-preview");
    expect(
      within(preview).getByRole("heading", { name: "差旅报销规范" }),
    ).toBeInTheDocument();
  });

  it("部门共享知识库详情页展示额外共享徽章，并支持在详情页直接编辑附加授权后同步刷新", async () => {
    const superAdmin = makeSuperAdmin();
    let currentBase = {
      ...KNOWLEDGE_BASE_A,
      id: "kb-detail-shared",
      name: "研发与财务共享知识库",
      owner_department_id: "dept-fin",
      visibility_grants: [
        {
          created_at: "2026-11-24T09:00:00Z",
          id: "g-owner",
          include_subdepartments: true,
          target_id: "dept-fin",
          target_type: "department" as const,
        },
        {
          created_at: "2026-11-24T09:00:00Z",
          id: "g-rd",
          include_subdepartments: true,
          target_id: "dept-rd",
          target_type: "department" as const,
        },
        {
          created_at: "2026-11-24T09:00:00Z",
          id: "g-role",
          include_subdepartments: false,
          target_id: "dept_admin",
          target_type: "role" as const,
        },
      ],
      visibility_scope: "department" as const,
    };

    const fetchMock = vi.fn(
      async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = requestUrl(input);
        if (url.pathname.endsWith("/auth/me")) {
          return jsonResponse(superAdmin);
        }
        if (url.pathname === "/api/v1/admin/org/departments") {
          return jsonResponse({
            items: [
              {
                created_at: "2026-10-01T00:00:00Z",
                external_id: "ext-fin",
                id: "dept-fin",
                name: "财务部",
                sort_order: 1,
                parent_id: "dept-root",
                path: "/dept-root/dept-fin/",
                status: "active",
                updated_at: "2026-11-24T00:00:00Z",
              },
              {
                created_at: "2026-10-01T00:00:00Z",
                external_id: "ext-rd",
                id: "dept-rd",
                name: "研发部",
                sort_order: 2,
                parent_id: "dept-root",
                path: "/dept-root/dept-rd/",
                status: "active",
                updated_at: "2026-11-24T00:00:00Z",
              },
            ],
          });
        }
        if (url.pathname === `/api/v1/knowledge-bases/${currentBase.id}`) {
          if (init?.method === "PATCH") {
            const body = JSON.parse(String(init.body)) as {
              visibility_grants?: Array<{
                include_subdepartments: boolean;
                target_id: string;
                target_type: "department" | "role";
              }>;
            };
            currentBase = {
              ...currentBase,
              visibility_grants: (body.visibility_grants ?? []).map(
                (grant, index) => ({
                  ...grant,
                  created_at: "2026-11-24T09:05:00Z",
                  id: `g-next-${index}`,
                }),
              ),
            };
            return jsonResponse(currentBase);
          }
          return jsonResponse(currentBase);
        }
        if (
          url.pathname === `/api/v1/knowledge-bases/${currentBase.id}/documents`
        ) {
          return jsonResponse(knowledgeListResponse([], 1, 10));
        }
        if (url.pathname === "/api/v1/knowledge-bases") {
          return jsonResponse(knowledgeListResponse([currentBase], 1, 12));
        }
        throw new Error(`Unexpected request: ${init?.method ?? "GET"} ${url}`);
      },
    );
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp(`/knowledge/${currentBase.id}`);
    expect(
      await screen.findByRole("heading", {
        level: 1,
        name: "研发与财务共享知识库",
      }),
    ).toBeInTheDocument();
    expect(screen.getByText("额外共享 2 项")).toBeInTheDocument();

    await user.click(
      screen.getByRole("button", { name: "更多知识库操作" }),
    );
    await user.click(
      await screen.findByRole("menuitem", { name: "编辑知识库" }),
    );
    const editDialog = screen.getByRole("dialog", { name: "编辑知识库" });
    await user.click(
      within(editDialog).getByRole("button", {
        name: "移除附加授权：部门管理员",
      }),
    );
    await user.click(
      within(editDialog).getByRole("button", { name: "保存知识库" }),
    );

    expect(await screen.findByText("额外共享 1 项")).toBeInTheDocument();
  });

  it("支持按文档标题搜索与状态筛选并展示底部分页总数", async () => {
    const readyDoc = makeKnowledgeDocument({
      id: "doc-search-ready",
      latest_version: makeKnowledgeVersion({
        chunk_count: 4,
        document_id: "doc-search-ready",
        id: "ver-search-ready",
        source_filename: "产品规划.pdf",
        source_kind: "file",
        source_mime_type: "application/pdf",
        source_size_bytes: 2048,
        status: "ready",
      }),
      title: "产品规划书",
    });
    const fetchMock = createFetchMock((url, init) => {
      if (url.pathname === `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}`) {
        return jsonResponse(KNOWLEDGE_BASE_A);
      }
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents`
      ) {
        return jsonResponse(
          knowledgeListResponse(
            [readyDoc],
            Number(url.searchParams.get("page") ?? 1),
            10,
            25,
          ),
        );
      }
      throw new Error(`Unexpected request: ${init?.method ?? "GET"} ${url}`);
    });
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp(`/knowledge/${KNOWLEDGE_BASE_A.id}`);

    expect(
      await screen.findByRole("button", { name: "产品规划书" }),
    ).toBeInTheDocument();
    expect(
      screen.getByText("共 25 份文档 · 第 1 / 3 页"),
    ).toBeInTheDocument();
    expect(screen.getByText("PDF")).toBeInTheDocument();

    await user.click(screen.getByRole("tab", { name: "已就绪" }));
    await waitFor(() => {
      expect(
        fetchMock.mock.calls.some(([input]) => {
          const url = requestUrl(input);
          return (
            url.pathname ===
              `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents` &&
            url.searchParams.get("status") === "ready"
          );
        }),
      ).toBe(true);
    });

    const searchInput = screen.getByRole("searchbox", { name: "搜索文档" });
    await user.type(searchInput, "规划{Enter}");
    await waitFor(() => {
      expect(
        fetchMock.mock.calls.some(([input]) => {
          const url = requestUrl(input);
          return (
            url.pathname ===
              `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents` &&
            url.searchParams.get("q") === "规划" &&
            url.searchParams.get("status") === "ready"
          );
        }),
      ).toBe(true);
    });
  });

  it("点击预览打开右侧抽屉并支持内容预览与检索分片切换", async () => {
    const mdDoc = makeKnowledgeDocument({
      id: "doc-preview-md",
      latest_version: makeKnowledgeVersion({
        chunk_count: 1,
        document_id: "doc-preview-md",
        id: "ver-preview-md",
        source_filename: "指南.md",
        source_kind: "file",
        source_mime_type: "text/markdown",
        source_size_bytes: 128,
        status: "ready",
      }),
      title: "接入指南",
    });
    const fetchMock = createFetchMock((url, init) => {
      if (url.pathname === `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}`) {
        return jsonResponse(KNOWLEDGE_BASE_A);
      }
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents`
      ) {
        return jsonResponse(knowledgeListResponse([mdDoc], 1, 10, 1));
      }
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents/${mdDoc.id}/versions/ver-preview-md/source`
      ) {
        return new Response("# 标题\n\n这是 Markdown 正文", {
          headers: {
            "Content-Disposition": "attachment; filename*=UTF-8''guide.md",
            "Content-Type": "text/markdown; charset=utf-8",
          },
          status: 200,
        });
      }
      if (
        url.pathname ===
        `/api/v1/knowledge-bases/${KNOWLEDGE_BASE_A.id}/documents/${mdDoc.id}/versions/ver-preview-md/chunks`
      ) {
        return jsonResponse(
          knowledgeListResponse(
            [
              {
                content: "分片内容第一段",
                id: "chunk-1",
                locator: { heading: "标题", kind: "markdown", start_line: 1 },
                ordinal: 0,
              },
            ],
            1,
            20,
            1,
          ),
        );
      }
      throw new Error(`Unexpected request: ${init?.method ?? "GET"} ${url}`);
    });
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp(`/knowledge/${KNOWLEDGE_BASE_A.id}`);

    await user.click(
      await screen.findByRole("button", { name: "预览文档：接入指南" }),
    );
    const sheet = await screen.findByTestId("knowledge-preview-sheet");
    expect(
      await within(sheet).findByText("这是 Markdown 正文"),
    ).toBeInTheDocument();

    await user.click(within(sheet).getByRole("tab", { name: /检索分片/ }));
    expect(
      await within(sheet).findByText("分片内容第一段"),
    ).toBeInTheDocument();
    expect(within(sheet).getByText("#1")).toBeInTheDocument();
    expect(
      within(sheet).getByText("共 1 个分片 · 第 1 / 1 页"),
    ).toBeInTheDocument();
  });
});
