import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";

import { getRequestUrl } from "../../test/fixtures";
import {
  makeLlmProvider,
  makeLlmProviderDriver,
  TEST_ADMIN,
} from "../../test/adminFixtures";
import { jsonResponse, renderApp } from "../../test/testUtils";

function requestUrl(input: RequestInfo | URL): URL {
  return new URL(getRequestUrl(input), "http://localhost");
}

const OPENAI_DRIVER = makeLlmProviderDriver({
  key: "standard_openai",
  display_name: "Standard OpenAI",
  supported_protocols: ["chat_completions"],
  default_protocol: "chat_completions",
  default_base_urls: { chat_completions: "https://api.openai.com/v1" },
  requires_base_url: true,
});

const ANTHROPIC_DRIVER = makeLlmProviderDriver({
  key: "standard_anthropic",
  display_name: "Standard Anthropic",
  supported_protocols: ["anthropic_messages"],
  default_protocol: "anthropic_messages",
  default_base_urls: { anthropic_messages: "https://api.anthropic.com" },
  requires_base_url: false,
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
      return jsonResponse({ items: [OPENAI_DRIVER, ANTHROPIC_DRIVER] });
    }
    const handled = handler(url, init);
    if (handled) {
      return handled;
    }
    throw new Error(`Unexpected request: ${init?.method ?? "GET"} ${url}`);
  });
}

describe("管理 LLM 供应商页", () => {
  it("展示供应商列表、注册供应商并展示同步摘要", async () => {
    const existing = makeLlmProvider({
      id: "provider-1",
      name: "生产 OpenAI",
      total_models: 3,
      enabled_models: 2,
    });
    let providers = [existing];
    const postBodies: Array<Record<string, unknown>> = [];

    vi.stubGlobal(
      "fetch",
      baseFetch((url, init) => {
        if (
          url.pathname === "/api/v1/admin/llm/providers" &&
          (!init?.method || init.method === "GET")
        ) {
          return jsonResponse({ items: providers });
        }
        if (
          url.pathname === "/api/v1/admin/llm/providers" &&
          init?.method === "POST"
        ) {
          const body = JSON.parse(String(init.body)) as Record<string, unknown>;
          postBodies.push(body);
          const created = makeLlmProvider({
            id: "provider-2",
            name: String(body.name),
            base_url: (body.base_url as string | null) ?? null,
          });
          providers = [...providers, created];
          return jsonResponse(
            {
              provider: created,
              sync_summary: {
                fetched_count: 5,
                added_count: 5,
                updated_count: 0,
                missing_count: 0,
                status: "success",
                error: null,
              },
            },
            201,
          );
        }
        return null;
      }),
    );

    const user = userEvent.setup();
    renderApp("/admin/providers");

    expect(
      await screen.findByRole("heading", { level: 1, name: "LLM 供应商" }),
    ).toBeInTheDocument();
    expect(await screen.findByText("生产 OpenAI")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "注册供应商" }));
    const dialog = screen.getByRole("dialog", { name: "注册 LLM 供应商" });
    await user.type(within(dialog).getByLabelText("供应商名称"), "备用网关");
    await user.type(within(dialog).getByLabelText(/^API Key/), "sk-new-key");
    await user.type(
      within(dialog).getByLabelText(/HTTPS Base URL/),
      "https://gateway.example/v1",
    );
    await user.click(within(dialog).getByRole("button", { name: "注册供应商" }));

    await waitFor(() => {
      expect(
        screen.queryByRole("dialog", { name: "注册 LLM 供应商" }),
      ).not.toBeInTheDocument();
    });
    expect(postBodies[0]).toMatchObject({
      name: "备用网关",
      driver_key: "standard_openai",
      api_key: "sk-new-key",
      base_url: "https://gateway.example/v1",
      auto_sync_models: true,
    });
    expect(
      await screen.findByText(/同步完成：拉取 5 个，新增 5 个/),
    ).toBeInTheDocument();
  });

  it("手动同步遇到 llm_provider_catalog_unsupported 时展示温和引导与模型管理入口", async () => {
    const provider = makeLlmProvider({
      id: "provider-anth",
      name: "Anthropic 直连",
      driver_key: "standard_anthropic",
      driver_display_name: "Standard Anthropic",
    });

    vi.stubGlobal(
      "fetch",
      baseFetch((url, init) => {
        if (url.pathname === "/api/v1/admin/llm/providers") {
          return jsonResponse({ items: [provider] });
        }
        if (
          url.pathname ===
            `/api/v1/admin/llm/providers/${provider.id}/sync-models` &&
          init?.method === "POST"
        ) {
          return jsonResponse({
            fetched_count: 0,
            added_count: 0,
            updated_count: 0,
            missing_count: 0,
            status: "failed",
            error: "llm_provider_catalog_unsupported",
          });
        }
        return null;
      }),
    );

    const user = userEvent.setup();
    renderApp("/admin/providers");

    await user.click(
      await screen.findByRole("button", { name: `同步模型：${provider.name}` }),
    );
    expect(
      await screen.findByText(/当前驱动不支持自动拉取模型目录/),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: /前往模型管理/ }),
    ).toHaveAttribute("href", "/admin/models");
  });

  it("卡片同步状态与 422 llm_provider_catalog_unsupported 异常均以温和引导展示", async () => {
    const provider = makeLlmProvider({
      id: "provider-no-cat",
      name: "无目录供应商",
      last_sync_status: "failed",
      last_sync_error: "llm_provider_catalog_unsupported",
    });

    vi.stubGlobal(
      "fetch",
      baseFetch((url, init) => {
        if (url.pathname === "/api/v1/admin/llm/providers") {
          return jsonResponse({ items: [provider] });
        }
        if (
          url.pathname ===
            `/api/v1/admin/llm/providers/${provider.id}/sync-models` &&
          init?.method === "POST"
        ) {
          return jsonResponse(
            { detail: "llm_provider_catalog_unsupported" },
            422,
          );
        }
        return null;
      }),
    );

    const user = userEvent.setup();
    renderApp("/admin/providers");

    const statusHint = await screen.findByText(
      "该供应商未提供模型目录接口，请手动添加模型",
    );
    expect(statusHint).toHaveClass("text-warning");

    await user.click(
      screen.getByRole("button", { name: `同步模型：${provider.name}` }),
    );
    expect(
      await screen.findByText(/当前供应商驱动不支持自动拉取模型目录/),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: /前往模型管理/ }),
    ).toHaveAttribute("href", "/admin/models");
  });
});
