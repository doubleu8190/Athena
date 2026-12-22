import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";

import { TEST_USER, getRequestUrl } from "../../test/fixtures";
import {
  makeCompressionPolicy,
  makeLlmProvider,
  makeLlmProviderDriver,
  makeModelProfile,
  TEST_ADMIN,
} from "../../test/adminFixtures";
import { jsonResponse, renderApp } from "../../test/testUtils";
import { adminKeys } from "./queryKeys";

function requestUrl(input: RequestInfo | URL): URL {
  return new URL(getRequestUrl(input), "http://localhost");
}

const DEFAULT_DRIVER = makeLlmProviderDriver({
  key: "standard_openai",
  display_name: "Standard OpenAI",
  supported_protocols: ["chat_completions"],
  default_protocol: "chat_completions",
  default_base_urls: { chat_completions: "https://llm.example/v1" },
  requires_base_url: true,
});

const DEFAULT_PROVIDER = makeLlmProvider({
  id: "provider-1",
  name: "默认供应商",
  driver_key: "standard_openai",
  driver_display_name: "Standard OpenAI",
  base_url: "https://llm.example/v1",
});

const PRIMARY = makeModelProfile({
  id: "model-primary",
  name: "主力模型",
});
const DISABLED = makeModelProfile({
  enabled: false,
  id: "model-disabled",
  model: "atlas-disabled",
  name: "备用模型",
});
const NO_TOOLS = makeModelProfile({
  id: "model-no-tools",
  model: "atlas-text-only",
  name: "纯文本模型",
  supports_parallel_tool_calls: false,
  supports_tools: false,
});

function baseFetch(
  handler: (
    url: URL,
    init?: RequestInit,
  ) => Response | Promise<Response> | null,
) {
  return vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = requestUrl(input);
    if (url.pathname.endsWith("/auth/me")) {
      return jsonResponse(TEST_ADMIN);
    }
    if (url.pathname === "/api/v1/admin/llm/provider-drivers") {
      return jsonResponse({ items: [DEFAULT_DRIVER] });
    }
    if (url.pathname === "/api/v1/admin/llm/providers") {
      return jsonResponse({ items: [DEFAULT_PROVIDER] });
    }
    const handled = handler(url, init);
    if (handled) {
      return handled;
    }
    throw new Error(`Unexpected request: ${init?.method ?? "GET"} ${url}`);
  });
}

describe("管理模型页", () => {
  function visibleProfileNames(): string[] {
    return screen
      .getAllByRole("heading", { level: 3 })
      .map((heading) => heading.textContent ?? "");
  }

  it("设默认只提交符合条件的版本，失败提示后重试成功", async () => {
    const eligible = makeModelProfile({
      id: "model-eligible",
      name: "候选模型",
    });
    const disabledProfile = makeModelProfile({
      enabled: false,
      id: "model-disabled-candidate",
      name: "停用模型",
    });
    let defaultCalls = 0;
    let currentDefaultId = PRIMARY.id;
    const fetchMock = baseFetch((url, init) => {
      if (
        url.pathname === "/api/v1/admin/llm/model-profiles" &&
        (!init?.method || init.method === "GET")
      ) {
        return jsonResponse({
          default_profile_id: currentDefaultId,
          items: [PRIMARY, eligible, disabledProfile],
        });
      }
      if (
        url.pathname === "/api/v1/admin/llm/model-profiles/default" &&
        init?.method === "PUT"
      ) {
        defaultCalls += 1;
        if (defaultCalls === 1) {
          return jsonResponse({ detail: "llm_model_profile_conflict" }, 409);
        }
        currentDefaultId = eligible.id;
        return jsonResponse(eligible);
      }
      if (url.pathname === "/api/v1/admin/llm/compression-policy") {
        return jsonResponse(
          makeCompressionPolicy({
            compression_model_profile_id: null,
            created_at: null,
            id: null,
            recent_ratio: null,
            recent_token_cap: null,
            summary_ratio: null,
            summary_token_cap: null,
            trigger_tokens: null,
          }),
        );
      }
      return null;
    });
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp("/admin/models");

    await screen.findByText(eligible.name);
    const disabledCard = screen
      .getAllByRole("heading", { name: disabledProfile.name })
      .map((heading) => heading.closest("li"))
      .find((element) => element !== null) as HTMLElement;
    expect(
      within(disabledCard).getByRole("button", { name: "设为默认" }),
    ).toBeDisabled();
    const eligibleCard = screen
      .getAllByRole("heading", { name: eligible.name })
      .map((heading) => heading.closest("li"))
      .find((element) => element !== null) as HTMLElement;
    await user.click(
      within(eligibleCard).getByRole("button", { name: "设为默认" }),
    );
    expect(
      await screen.findByText(/该模型配置与已有版本冲突/),
    ).toBeInTheDocument();
    expect(within(eligibleCard).queryByText("当前默认")).not.toBeInTheDocument();

    await user.click(
      within(eligibleCard).getByRole("button", { name: "设为默认" }),
    );
    await waitFor(() => {
      expect(within(eligibleCard).getByText("当前默认")).toBeInTheDocument();
    });
  });

  it("默认版本置顶，其余版本按创建时间倒序并每页展示五项", async () => {
    const defaultProfile = makeModelProfile({
      created_at: "2026-01-01T00:00:00Z",
      id: "model-default-oldest",
      name: "默认旧版本",
    });
    const datedProfiles = Array.from({ length: 11 }, (_, index) =>
      makeModelProfile({
        created_at: `2026-01-${String(index + 2).padStart(2, "0")}T00:00:00Z`,
        id: `model-${index + 1}`,
        name: `版本 ${String(index + 1).padStart(2, "0")}`,
      }),
    );
    const profiles = [defaultProfile, ...datedProfiles];
    let defaultProfileId = defaultProfile.id;
    const fetchMock = baseFetch((url, init) => {
      if (
        url.pathname === "/api/v1/admin/llm/model-profiles" &&
        (!init?.method || init.method === "GET")
      ) {
        return jsonResponse({
          default_profile_id: defaultProfileId,
          items: [...profiles].reverse(),
        });
      }
      if (
        url.pathname === "/api/v1/admin/llm/model-profiles/default" &&
        init?.method === "PUT"
      ) {
        const profileId = (
          JSON.parse(String(init.body)) as { profile_id: string }
        ).profile_id;
        const selected = profiles.find((profile) => profile.id === profileId);
        if (!selected) {
          throw new Error(`Unknown model profile: ${profileId}`);
        }
        defaultProfileId = selected.id;
        return jsonResponse(selected);
      }
      if (url.pathname === "/api/v1/admin/llm/compression-policy") {
        return jsonResponse(
          makeCompressionPolicy({
            compression_model_profile_id: null,
            created_at: null,
            id: null,
            recent_ratio: null,
            recent_token_cap: null,
            summary_ratio: null,
            summary_token_cap: null,
            trigger_tokens: null,
          }),
        );
      }
      return null;
    });
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp("/admin/models");

    await screen.findByText(defaultProfile.name);
    expect(await screen.findByText("共 12 个版本")).toBeInTheDocument();
    expect(visibleProfileNames()).toEqual([
      defaultProfile.name,
      "版本 11",
      "版本 10",
      "版本 09",
      "版本 08",
    ]);

    await user.click(screen.getByRole("button", { name: "下一页" }));
    expect(visibleProfileNames()).toEqual([
      "版本 07",
      "版本 06",
      "版本 05",
      "版本 04",
      "版本 03",
    ]);
  });

  it("创建表单绑定供应商与协议，不再包含 api_key 或 base_url 输入", async () => {
    const created = makeModelProfile({
      id: "model-created",
      name: "审核模型",
      model: "atlas-review",
    });
    const postBodies: Array<Record<string, unknown>> = [];
    vi.stubGlobal(
      "fetch",
      baseFetch((url, init) => {
        if (
          url.pathname === "/api/v1/admin/llm/model-profiles" &&
          init?.method === "POST"
        ) {
          postBodies.push(JSON.parse(String(init.body)) as Record<string, unknown>);
          return jsonResponse(created, 201);
        }
        if (url.pathname === "/api/v1/admin/llm/model-profiles") {
          return jsonResponse({ default_profile_id: null, items: [created] });
        }
        if (url.pathname === "/api/v1/admin/llm/compression-policy") {
          return jsonResponse(makeCompressionPolicy({ id: null }));
        }
        return null;
      }),
    );
    const user = userEvent.setup();
    renderApp("/admin/models");

    await screen.findByRole("heading", { level: 1, name: "模型与压缩策略" });
    await user.click(screen.getByRole("button", { name: "创建模型版本" }));
    const dialog = screen.getByRole("dialog", { name: "创建模型版本" });

    expect(within(dialog).queryByLabelText(/^API Key/)).not.toBeInTheDocument();
    expect(
      within(dialog).queryByLabelText(/^HTTPS Base URL/),
    ).not.toBeInTheDocument();
    expect(
      within(dialog).getByText("https://llm.example/v1"),
    ).toBeInTheDocument();

    await user.type(within(dialog).getByLabelText("版本名称"), "审核模型");
    await user.type(within(dialog).getByLabelText("模型标识"), "atlas-review");
    await user.click(within(dialog).getByRole("button", { name: "创建模型版本" }));

    await waitFor(() => {
      expect(
        screen.queryByRole("dialog", { name: "创建模型版本" }),
      ).not.toBeInTheDocument();
    });
    expect(postBodies[0]).toMatchObject({
      provider_id: "provider-1",
      protocol: "chat_completions",
      model: "atlas-review",
      name: "审核模型",
    });
    expect(postBodies[0]).not.toHaveProperty("api_key");
    expect(postBodies[0]).not.toHaveProperty("base_url");
  });

  it("展示真实字段、同步告警徽章并确认停用当前默认版本", async () => {
    const missingModel = makeModelProfile({
      id: "model-missing",
      name: "上游下线模型",
      sync_source: "synced",
      sync_status: "missing_upstream",
    });
    let profiles = [PRIMARY, DISABLED, NO_TOOLS, missingModel];
    const fetchMock = baseFetch((url, init) => {
      if (
        url.pathname === "/api/v1/admin/llm/model-profiles" &&
        (!init?.method || init.method === "GET")
      ) {
        return jsonResponse({
          default_profile_id: PRIMARY.id,
          items: profiles,
        });
      }
      if (
        url.pathname ===
          `/api/v1/admin/llm/model-profiles/${PRIMARY.id}/enabled` &&
        init?.method === "PUT"
      ) {
        const disabled = { ...PRIMARY, enabled: false };
        profiles = [disabled, DISABLED, NO_TOOLS, missingModel];
        return jsonResponse(disabled);
      }
      if (url.pathname === "/api/v1/admin/llm/compression-policy") {
        return jsonResponse(makeCompressionPolicy());
      }
      return null;
    });
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();

    renderApp("/admin/models");

    expect(
      await screen.findByRole("heading", { level: 1, name: "模型与压缩策略" }),
    ).toBeInTheDocument();
    expect(await screen.findByText("共 4 个版本")).toBeInTheDocument();
    expect(screen.getByText("上游已下线")).toBeInTheDocument();
    expect(screen.getByText("当前默认")).toBeInTheDocument();

    const primaryCard = screen
      .getAllByRole("heading", { name: PRIMARY.name })
      .find((heading) => heading.closest("li"))
      ?.closest("li") as HTMLElement;
    await user.click(within(primaryCard).getByRole("button", { name: "停用版本" }));
    const dialog = screen.getByRole("dialog", { name: "停用当前默认模型" });
    await user.click(
      within(dialog).getByRole("checkbox", { name: /我了解新 Run 可能失败/ }),
    );
    await user.click(
      within(dialog).getByRole("button", { name: "确认停用默认版本" }),
    );

    await waitFor(() => {
      expect(within(primaryCard).getByText("已停用")).toBeInTheDocument();
    });
  });

  it("支持局部编辑模型配置并处理 409 版本冲突", async () => {
    let profile = makeModelProfile({
      id: "model-editable",
      name: "日常模型",
      scenario_label: "日常办公",
      version: 1,
    });
    let listCalls = 0;
    let patchCalls = 0;
    const patchBodies: Array<Record<string, unknown>> = [];

    vi.stubGlobal(
      "fetch",
      baseFetch((url, init) => {
        if (
          url.pathname === "/api/v1/admin/llm/model-profiles" &&
          (!init?.method || init.method === "GET")
        ) {
          listCalls += 1;
          if (listCalls >= 2 && patchCalls === 1) {
            profile = { ...profile, name: "日常模型 v2", version: 2 };
          }
          return jsonResponse({
            default_profile_id: profile.id,
            items: [profile],
          });
        }
        if (
          url.pathname === `/api/v1/admin/llm/model-profiles/${profile.id}` &&
          init?.method === "PATCH"
        ) {
          patchCalls += 1;
          const body = JSON.parse(String(init.body)) as Record<string, unknown>;
          patchBodies.push(body);
          if (patchCalls === 1) {
            return jsonResponse(
              { detail: "model_profile_version_conflict" },
              409,
            );
          }
          profile = {
            ...profile,
            scenario_label: (body.scenario_label as string | null) ?? null,
            version: 3,
          };
          return jsonResponse(profile);
        }
        if (url.pathname === "/api/v1/admin/llm/compression-policy") {
          return jsonResponse(makeCompressionPolicy());
        }
        return null;
      }),
    );
    const user = userEvent.setup();
    renderApp("/admin/models");

    await user.click(
      await screen.findByRole("button", { name: "编辑配置：日常模型" }),
    );
    const dialog = screen.getByRole("dialog", { name: "编辑模型配置" });
    expect(within(dialog).getByLabelText("所属供应商")).toBeDisabled();
    await user.click(within(dialog).getByRole("button", { name: "保存修改" }));
    expect(
      await within(dialog).findByText(
        "模型配置已被其他管理员修改，请刷新最新配置后重试。",
      ),
    ).toBeInTheDocument();
    expect(patchBodies[0]).not.toHaveProperty("api_key");
    expect(patchBodies[0]).not.toHaveProperty("base_url");

    await user.click(within(dialog).getByRole("button", { name: "刷新最新配置" }));
    await waitFor(() => {
      expect(within(dialog).getByLabelText("版本名称")).toHaveValue(
        "日常模型 v2",
      );
    });
    const labelInput = within(dialog).getByLabelText("场景标签（可选）");
    await user.clear(labelInput);
    await user.type(labelInput, "新版办公");
    await user.click(within(dialog).getByRole("button", { name: "保存修改" }));
    await waitFor(() => {
      expect(
        screen.queryByRole("dialog", { name: "编辑模型配置" }),
      ).not.toBeInTheDocument();
    });
    expect(await screen.findByText("新版办公")).toBeInTheDocument();
  });

  it("403 admin_required 会清空管理缓存并重新核验为无权限", async () => {
    let authCalls = 0;
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = requestUrl(input);
      if (url.pathname.endsWith("/auth/me")) {
        authCalls += 1;
        return jsonResponse(authCalls === 1 ? TEST_ADMIN : TEST_USER);
      }
      if (url.pathname.startsWith("/api/v1/admin/")) {
        return jsonResponse({ detail: "admin_required" }, 403);
      }
      throw new Error(`Unexpected request: ${url}`);
    });
    vi.stubGlobal("fetch", fetchMock);

    const app = renderApp("/admin/models");

    expect(
      await screen.findByRole("heading", { name: "当前账号没有管理员权限" }),
    ).toBeInTheDocument();
    expect(authCalls).toBeGreaterThanOrEqual(2);
    expect(
      app.client.getQueryCache().findAll({ queryKey: adminKeys.all }),
    ).toHaveLength(0);
  });

  it("删除目录同步模型时提示可能被重新同步", async () => {
    const synced = makeModelProfile({
      id: "model-synced",
      name: "同步模型",
      sync_source: "synced",
    });
    vi.stubGlobal(
      "fetch",
      baseFetch((url, init) => {
        if (url.pathname === "/api/v1/admin/llm/model-profiles") {
          return jsonResponse({ default_profile_id: null, items: [synced] });
        }
        if (
          url.pathname === `/api/v1/admin/llm/model-profiles/${synced.id}` &&
          init?.method === "DELETE"
        ) {
          return new Response(null, { status: 204 });
        }
        if (url.pathname === "/api/v1/admin/llm/compression-policy") {
          return jsonResponse(makeCompressionPolicy({ id: null }));
        }
        return null;
      }),
    );
    const user = userEvent.setup();
    renderApp("/admin/models");

    await user.click(
      await screen.findByRole("button", { name: "删除模型：同步模型" }),
    );
    const dialog = screen.getByRole("dialog", { name: "删除模型「同步模型」" });
    expect(
      within(dialog).getByText(/下次执行同步时可能再次出现/),
    ).toBeInTheDocument();
  });
});
