import type { AdminPageQuery, AdminToolsQuery, SystemPromptKind } from "./model";
import { ADMIN_QUERY_ROOT } from "../../app/queryClient";

export const adminKeys = {
  all: ADMIN_QUERY_ROOT,
  compressionPolicy: () =>
    ["admin", "llm", "compression-policy"] as const,
  mcpServer: (serverId: string) =>
    ["admin", "mcp", "servers", "detail", serverId] as const,
  mcpServers: (query: AdminPageQuery) =>
    [
      "admin",
      "mcp",
      "servers",
      "list",
      query.page,
      query.pageSize,
    ] as const,
  mcpServersAll: () => ["admin", "mcp", "servers"] as const,
  mcpServersAllPages: () => ["admin", "mcp", "servers", "all"] as const,
  llmProviderDrivers: () =>
    ["admin", "llm", "provider-drivers"] as const,
  llmProviders: () =>
    ["admin", "llm", "providers"] as const,
  modelProfiles: (filters?: { providerId?: string | null; enabled?: boolean | null }) =>
    filters === undefined
      ? (["admin", "llm", "model-profiles"] as const)
      : ([
          "admin",
          "llm",
          "model-profiles",
          filters.providerId ?? null,
          filters.enabled ?? null,
        ] as const),
  modelProfilesAll: () =>
    ["admin", "llm", "model-profiles"] as const,
  skill: (skillId: string) =>
    ["admin", "skills", "detail", skillId] as const,
  skillVersion: (skillId: string, versionId: string) =>
    [
      "admin",
      "skills",
      "versions",
      skillId,
      "detail",
      versionId,
    ] as const,
  skillVersions: (
    skillId: string,
    page: number,
    pageSize: number,
  ) =>
    [
      "admin",
      "skills",
      "versions",
      skillId,
      "list",
      page,
      pageSize,
    ] as const,
  skillVersionsAll: (skillId: string) =>
    ["admin", "skills", "versions", skillId] as const,
  skills: () => ["admin", "skills", "list"] as const,
  skillsAll: () => ["admin", "skills"] as const,
  systemPrompt: (kind: SystemPromptKind) =>
    ["admin", "system-prompts", kind, "current"] as const,
  systemPromptVersion: (
    kind: SystemPromptKind,
    versionId: string,
  ) =>
    [
      "admin",
      "system-prompts",
      kind,
      "versions",
      "detail",
      versionId,
    ] as const,
  systemPromptVersions: (
    kind: SystemPromptKind,
    query: AdminPageQuery,
  ) =>
    [
      "admin",
      "system-prompts",
      kind,
      "versions",
      "list",
      query.page,
      query.pageSize,
    ] as const,
  systemPromptVersionsAll: (kind: SystemPromptKind) =>
    [
      "admin",
      "system-prompts",
      kind,
      "versions",
    ] as const,
  tools: (query: AdminToolsQuery) =>
    [
      "admin",
      "tools",
      "list",
      query.page,
      query.pageSize,
      query.serverId ?? null,
    ] as const,
  toolsAll: () => ["admin", "tools"] as const,
  subagents: (query: AdminPageQuery) =>
    [
      "admin",
      "subagents",
      "list",
      query.page,
      query.pageSize,
    ] as const,
  subagentsAll: () => ["admin", "subagents"] as const,
  subagent: (subagentId: string) =>
    ["admin", "subagents", "detail", subagentId] as const,
  subagentAvailableTools: () =>
    ["admin", "subagents", "available-tools"] as const,
  orgDepartments: (includeArchived = false) =>
    ["admin", "org", "departments", includeArchived] as const,
};
