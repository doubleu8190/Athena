import {
  useMutation,
  useQuery,
  useQueryClient,
  type QueryKey,
} from "@tanstack/react-query";

import {
  authIdentityChangedError,
  getAuthIdentityEpoch,
  isAuthIdentityCurrent,
} from "../../shared/api/client";
import {
  batchUpdateAdminToolApproval,
  createLlmProvider,
  createMcpServer,
  createModelProfile,
  createSubagent,
  deleteLlmProvider,
  deleteMcpServer,
  deleteModelProfile,
  deleteSubagent,
  generateAdminToolResultSummaryTemplate,
  generateAdminToolSummaryTemplate,
  getCompressionPolicy,
  getMcpServer,
  getSubagent,
  getSystemPrompt,
  getSystemPromptVersion,
  listAdminOrgDepartments,
  listAdminTools,
  listLlmProviderDrivers,
  listLlmProviders,
  listMcpServers,
  listModelProfiles,
  listSubagentAvailableTools,
  listSubagents,
  listSystemPromptVersions,
  patchMcpServer,
  rediscoverMcpServer,
  restoreSystemPrompt,
  saveSystemPrompt,
  setDefaultModelProfile,
  setLlmProviderEnabled,
  setMcpServerEnabled,
  setModelProfileEnabled,
  setSubagentEnabled,
  syncLlmProviderModels,
  updateAdminToolMetadata,
  updateCompressionPolicy,
  updateLlmProvider,
  updateMcpServer,
  updateModelProfile,
  updateSubagent,
  updateToolApprovalPolicy,
} from "./api";
import type {
  AdminPageQuery,
  AdminTool,
  AdminToolBatchApprovalInput,
  AdminToolListResponse,
  AdminToolUpdateInput,
  AdminToolsQuery,
  CompressionPolicyInput,
  LlmProviderCreateInput,
  LlmProviderUpdateInput,
  McpServer,
  McpServerEnabledInput,
  McpServerPatchInput,
  McpServerUpdateInput,
  McpServerWriteInput,
  ModelProfile,
  ModelProfileCreateInput,
  ModelProfileListParams,
  ModelProfileUpdateInput,
  SubagentCreateInput,
  SubagentUpdateInput,
  SystemPromptKind,
} from "./model";
import { adminKeys } from "./queryKeys";
import { isAdminForbidden } from "./errorMessages";

export function useLlmProviderDrivers(enabled = true) {
  return useQuery({
    enabled,
    queryKey: adminKeys.llmProviderDrivers(),
    queryFn: listLlmProviderDrivers,
    staleTime: 5 * 60 * 1000,
  });
}

export function useLlmProviders(enabled = true) {
  return useQuery({
    enabled,
    queryKey: adminKeys.llmProviders(),
    queryFn: listLlmProviders,
  });
}

async function invalidateLlmCatalog(
  queryClient: ReturnType<typeof useQueryClient>,
) {
  await Promise.all([
    queryClient.invalidateQueries({ queryKey: adminKeys.llmProviders() }),
    queryClient.invalidateQueries({ queryKey: adminKeys.modelProfilesAll() }),
    queryClient.invalidateQueries({ queryKey: adminKeys.compressionPolicy() }),
  ]);
}

export function useCreateLlmProviderMutation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (input: LlmProviderCreateInput) => createLlmProvider(input),
    onSuccess: async () => {
      await invalidateLlmCatalog(queryClient);
    },
  });
}

export function useUpdateLlmProviderMutation(providerId: string) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (input: LlmProviderUpdateInput) =>
      updateLlmProvider(providerId, input),
    onSuccess: async () => {
      await invalidateLlmCatalog(queryClient);
    },
  });
}

export function useSetLlmProviderEnabledMutation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({
      enabled,
      providerId,
    }: {
      enabled: boolean;
      providerId: string;
    }) => setLlmProviderEnabled(providerId, enabled),
    onSuccess: async () => {
      await invalidateLlmCatalog(queryClient);
    },
  });
}

export function useDeleteLlmProviderMutation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (providerId: string) => deleteLlmProvider(providerId),
    onSuccess: async () => {
      await invalidateLlmCatalog(queryClient);
    },
  });
}

export function useSyncLlmProviderModelsMutation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (providerId: string) => syncLlmProviderModels(providerId),
    onSuccess: async () => {
      await invalidateLlmCatalog(queryClient);
    },
  });
}

export function useModelProfiles(
  enabledOrParams: boolean | ModelProfileListParams = true,
) {
  const enabled = typeof enabledOrParams === "boolean" ? enabledOrParams : true;
  const params =
    typeof enabledOrParams === "object" ? enabledOrParams : undefined;
  return useQuery({
    enabled,
    queryKey: adminKeys.modelProfiles(params),
    queryFn: () => listModelProfiles(params),
  });
}

export function useCompressionPolicy() {
  return useQuery({
    queryKey: adminKeys.compressionPolicy(),
    queryFn: getCompressionPolicy,
  });
}

export function useSystemPrompt(kind: SystemPromptKind) {
  return useQuery({
    queryKey: adminKeys.systemPrompt(kind),
    queryFn: () => getSystemPrompt(kind),
  });
}

export function useSystemPromptVersions(
  kind: SystemPromptKind,
  query: AdminPageQuery,
) {
  return useQuery({
    queryKey: adminKeys.systemPromptVersions(kind, query),
    queryFn: () => listSystemPromptVersions(kind, query),
  });
}

export function useSystemPromptVersion(
  kind: SystemPromptKind,
  versionId: string | null,
) {
  return useQuery({
    queryKey: adminKeys.systemPromptVersion(kind, versionId ?? ""),
    queryFn: () => getSystemPromptVersion(kind, versionId ?? ""),
    enabled: Boolean(versionId),
    refetchOnMount: "always",
    staleTime: 0,
  });
}

async function refreshSystemPromptQueries(
  queryClient: ReturnType<typeof useQueryClient>,
  kind: SystemPromptKind,
  version: Awaited<ReturnType<typeof saveSystemPrompt>>,
) {
  queryClient.setQueryData(adminKeys.systemPrompt(kind), version);
  await queryClient.invalidateQueries({
    queryKey: adminKeys.systemPromptVersionsAll(kind),
  });
}

export function useSaveSystemPromptMutation(kind: SystemPromptKind) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({
      content,
      expectedCurrentVersionId,
      identityEpoch,
    }: {
      content: string;
      expectedCurrentVersionId: string;
      identityEpoch: number;
    }) => {
      if (!isAuthIdentityCurrent(identityEpoch)) {
        // 保存提交前再次核对身份，旧页面不能借用新管理员 Cookie 写入提示词。
        throw authIdentityChangedError();
      }
      return saveSystemPrompt(kind, content, expectedCurrentVersionId);
    },
    onSuccess: async (version, variables) => {
      if (!isAuthIdentityCurrent(variables.identityEpoch)) {
        // 响应解析与回调之间也可能发生账号切换，禁止旧版本覆盖新身份缓存。
        return;
      }
      await refreshSystemPromptQueries(queryClient, kind, version);
    },
  });
}

export function useRestoreSystemPromptMutation(kind: SystemPromptKind) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({
      expectedCurrentVersionId,
      identityEpoch,
      sourceVersionId,
    }: {
      expectedCurrentVersionId: string;
      identityEpoch: number;
      sourceVersionId: string;
    }) => {
      if (!isAuthIdentityCurrent(identityEpoch)) {
        // 恢复同样会立即切换全局配置，跨身份时必须中止而不是复用当前 Cookie。
        throw authIdentityChangedError();
      }
      return restoreSystemPrompt(
        kind,
        sourceVersionId,
        expectedCurrentVersionId,
      );
    },
    onSuccess: async (version, variables) => {
      if (!isAuthIdentityCurrent(variables.identityEpoch)) {
        // 迟到的恢复结果只能属于旧身份，不得污染新身份的管理缓存。
        return;
      }
      await refreshSystemPromptQueries(queryClient, kind, version);
    },
  });
}

export function useCreateModelProfileMutation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (input: ModelProfileCreateInput) =>
      createModelProfile(input),
    onSuccess: async () => {
      await invalidateLlmCatalog(queryClient);
    },
  });
}

export function useUpdateModelProfileMutation(profileId: string) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (input: ModelProfileUpdateInput) =>
      updateModelProfile(profileId, input),
    onSuccess: async (profile) => {
      queryClient.setQueryData<{
        items: ModelProfile[];
        default_profile_id: string | null;
      }>(adminKeys.modelProfiles(), (current) =>
        current
          ? {
              ...current,
              items: current.items.map((item) =>
                item.id === profile.id ? profile : item,
              ),
            }
          : current,
      );
      await invalidateLlmCatalog(queryClient);
    },
  });
}

export function useDeleteModelProfileMutation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (profileId: string) => deleteModelProfile(profileId),
    onSuccess: async () => {
      await invalidateLlmCatalog(queryClient);
    },
  });
}

export function useSetModelProfileEnabledMutation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({
      enabled,
      profileId,
    }: {
      enabled: boolean;
      profileId: string;
    }) => setModelProfileEnabled(profileId, enabled),
    onSuccess: async (profile) => {
      queryClient.setQueryData<{
        items: ModelProfile[];
        default_profile_id: string | null;
      }>(adminKeys.modelProfiles(), (current) =>
        current
          ? {
              ...current,
              items: current.items.map((item) =>
                item.id === profile.id ? profile : item,
              ),
            }
          : current,
      );
      await invalidateLlmCatalog(queryClient);
    },
  });
}

export function useSetDefaultModelProfileMutation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (profileId: string) =>
      setDefaultModelProfile(profileId),
    onSuccess: async (profile) => {
      queryClient.setQueryData<{
        items: ModelProfile[];
        default_profile_id: string | null;
      }>(adminKeys.modelProfiles(), (current) =>
        current
          ? {
              ...current,
              default_profile_id: profile.id,
              items: current.items.map((item) =>
                item.id === profile.id ? profile : item,
              ),
            }
          : current,
      );
      await invalidateLlmCatalog(queryClient);
    },
  });
}

export function useUpdateCompressionPolicyMutation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (input: CompressionPolicyInput) =>
      updateCompressionPolicy(input),
    onSuccess: async (policy) => {
      queryClient.setQueryData(
        adminKeys.compressionPolicy(),
        policy,
      );
    },
  });
}

export function useMcpServers(query: AdminPageQuery) {
  return useQuery({
    queryKey: adminKeys.mcpServers(query),
    queryFn: () => listMcpServers(query),
  });
}

const MCP_SERVER_FILTER_PAGE_SIZE = 100;
const MCP_SERVER_FILTER_MAX_PAGES = 20;

export function useAllMcpServers() {
  return useQuery({
    queryKey: adminKeys.mcpServersAllPages(),
    queryFn: async () => {
      const seenIds = new Set<string>();
      const items: McpServer[] = [];
      let total = 0;

      for (let page = 1; page <= MCP_SERVER_FILTER_MAX_PAGES; page += 1) {
        const response = await listMcpServers({
          page,
          pageSize: MCP_SERVER_FILTER_PAGE_SIZE,
        });
        total = response.total;
        for (const server of response.items) {
          if (!seenIds.has(server.id)) {
            seenIds.add(server.id);
            items.push(server);
          }
        }
        if (
          items.length >= total ||
          response.items.length < MCP_SERVER_FILTER_PAGE_SIZE
        ) {
          break;
        }
      }

      return {
        items,
        total,
        truncated: items.length < total,
      };
    },
  });
}

export function useMcpServer(
  serverId: string | undefined,
  enabled: boolean,
) {
  return useQuery({
    queryKey: adminKeys.mcpServer(serverId ?? ""),
    queryFn: () => getMcpServer(serverId ?? ""),
    enabled: Boolean(serverId) && enabled,
    refetchOnMount: "always",
    staleTime: 0,
  });
}

async function syncMcpCatalogCaches(
  queryClient: ReturnType<typeof useQueryClient>,
  server: McpServer,
) {
  queryClient.setQueryData(adminKeys.mcpServer(server.id), server);
  // Server 变更（新建、编辑、启停、重发现）会同步影响工具目录与可选工具列表。
  await Promise.all([
    queryClient.invalidateQueries({
      queryKey: adminKeys.mcpServersAll(),
    }),
    queryClient.invalidateQueries({
      queryKey: adminKeys.toolsAll(),
    }),
  ]);
}

export function useCreateMcpServerMutation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (input: McpServerWriteInput) =>
      createMcpServer(input),
    onSuccess: async (server) => {
      await syncMcpCatalogCaches(queryClient, server);
    },
  });
}

export function useUpdateMcpServerMutation(serverId: string) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (input: McpServerUpdateInput) =>
      updateMcpServer(serverId, input),
    onSuccess: async (server) => {
      await syncMcpCatalogCaches(queryClient, server);
    },
  });
}

export function usePatchMcpServerMutation(serverId: string) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (input: McpServerPatchInput) =>
      patchMcpServer(serverId, input),
    onSuccess: async (server) => {
      await syncMcpCatalogCaches(queryClient, server);
    },
  });
}

export function useSetMcpServerEnabledMutation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({
      input,
      serverId,
    }: {
      serverId: string;
      input: McpServerEnabledInput;
    }) => setMcpServerEnabled(serverId, input),
    onSuccess: async (server) => {
      await syncMcpCatalogCaches(queryClient, server);
    },
  });
}

export function useRediscoverMcpServerMutation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (serverId: string) => rediscoverMcpServer(serverId),
    onSuccess: async (server) => {
      await syncMcpCatalogCaches(queryClient, server);
    },
  });
}

export function useDeleteMcpServerMutation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (serverId: string) => deleteMcpServer(serverId),
    onSuccess: async (_data, serverId) => {
      queryClient.removeQueries({
        queryKey: adminKeys.mcpServer(serverId),
      });
      await Promise.all([
        queryClient.invalidateQueries({
          queryKey: adminKeys.mcpServersAll(),
        }),
        queryClient.invalidateQueries({
          queryKey: adminKeys.toolsAll(),
        }),
      ]);
    },
  });
}

export function useAdminTools(query: AdminToolsQuery) {
  return useQuery({
    queryKey: adminKeys.tools(query),
    queryFn: () => listAdminTools(query),
  });
}

interface ToolListMutationContext {
  identityEpoch: number;
  previous: Array<[QueryKey, AdminToolListResponse | undefined]>;
}

interface ToolApprovalMutationVariables {
  identityEpoch: number;
  requiresApproval: boolean;
  toolId: string;
}

function useOptimisticToolToggleMutation<
  TVariables extends { identityEpoch: number; toolId: string },
>({
  applyOptimistic,
  mutateTool,
}: {
  applyOptimistic: (tool: AdminTool, variables: TVariables) => AdminTool;
  mutateTool: (variables: TVariables) => Promise<AdminTool>;
}) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (variables: TVariables) => {
      if (!isAuthIdentityCurrent(variables.identityEpoch)) {
        // 即使 onMutate 刚结束，旧页面也不能用新身份 Cookie 发出写入。
        throw authIdentityChangedError();
      }
      return mutateTool(variables);
    },
    onMutate: async (variables): Promise<ToolListMutationContext> => {
      // mutation 一旦跨越登录边界，后续成功、失败和失效都不能再碰新用户缓存。
      await queryClient.cancelQueries({
        queryKey: adminKeys.toolsAll(),
      });
      if (!isAuthIdentityCurrent(variables.identityEpoch)) {
        // 在 mutationFn 执行前中止，避免旧页面的操作携带新身份 Cookie 发出。
        throw authIdentityChangedError();
      }
      const previous = queryClient.getQueriesData<AdminToolListResponse>({
        queryKey: adminKeys.toolsAll(),
      });
      // 先乐观切换当前工具，失败时按 snapshot 回滚，避免界面保留未保存状态。
      queryClient.setQueriesData<AdminToolListResponse>(
        { queryKey: adminKeys.toolsAll() },
        (current) =>
          current
            ? {
                ...current,
                items: current.items.map((tool) =>
                  tool.tool_id === variables.toolId
                    ? applyOptimistic(tool, variables)
                    : tool,
                ),
              }
            : current,
      );
      return { identityEpoch: variables.identityEpoch, previous };
    },
    onError: (error, _variables, context) => {
      if (!context || !isAuthIdentityCurrent(context.identityEpoch)) {
        return;
      }
      if (isAdminForbidden(error)) {
        // 403 时全局权限处理已删除管理缓存，禁止乐观回滚把旧数据重新写回。
        return;
      }
      context.previous.forEach(([key, data]) => {
        queryClient.setQueryData(key, data);
      });
    },
    onSuccess: (updated, _variables, context) => {
      if (!context || !isAuthIdentityCurrent(context.identityEpoch)) {
        return;
      }
      queryClient.setQueriesData<AdminToolListResponse>(
        { queryKey: adminKeys.toolsAll() },
        (current) =>
          current
            ? {
                ...current,
                items: current.items.map((tool) =>
                  tool.tool_id === updated.tool_id ? updated : tool,
                ),
              }
            : current,
      );
    },
    onSettled: async (_data, _error, _variables, context) => {
      if (!context || !isAuthIdentityCurrent(context.identityEpoch)) {
        return;
      }
      await queryClient.invalidateQueries({
        queryKey: adminKeys.toolsAll(),
      });
    },
  });
}

export function useUpdateToolApprovalMutation() {
  return useOptimisticToolToggleMutation<ToolApprovalMutationVariables>({
    applyOptimistic: (tool, { requiresApproval }) => ({
      ...tool,
      requires_approval: requiresApproval,
    }),
    mutateTool: ({ requiresApproval, toolId }) =>
      updateToolApprovalPolicy(toolId, requiresApproval),
  });
}

export function useUpdateToolApprovalForRow(): {
  error: unknown;
  isPending: boolean;
  pendingToolId: string | null;
  reset: () => void;
  update: (tool: AdminTool) => void;
} {
  const mutation = useUpdateToolApprovalMutation();
  return {
    error: mutation.error,
    isPending: mutation.isPending,
    pendingToolId: mutation.variables?.toolId ?? null,
    reset: mutation.reset,
    update: (tool) => {
      mutation.mutate({
        identityEpoch: getAuthIdentityEpoch(),
        requiresApproval: !tool.requires_approval,
        toolId: tool.tool_id,
      });
    },
  };
}

export function useUpdateAdminToolMetadataMutation(toolId: string) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({
      identityEpoch,
      input,
    }: {
      identityEpoch: number;
      input: AdminToolUpdateInput;
    }) => {
      if (!isAuthIdentityCurrent(identityEpoch)) {
        throw authIdentityChangedError();
      }
      return updateAdminToolMetadata(toolId, input);
    },
    onSuccess: async (updated, variables) => {
      if (!isAuthIdentityCurrent(variables.identityEpoch)) {
        return;
      }
      queryClient.setQueriesData<AdminToolListResponse>(
        { queryKey: adminKeys.toolsAll() },
        (current) =>
          current
            ? {
                ...current,
                items: current.items.map((tool) =>
                  tool.tool_id === updated.tool_id ? updated : tool,
                ),
              }
            : current,
      );
      await queryClient.invalidateQueries({
        queryKey: adminKeys.toolsAll(),
      });
    },
  });
}

export function useGenerateAdminToolSummaryTemplateMutation(toolId: string) {
  return useMutation({
    mutationFn: ({
      identityEpoch,
      signal,
    }: {
      identityEpoch: number;
      signal?: AbortSignal;
    }) => {
      if (!isAuthIdentityCurrent(identityEpoch)) {
        throw authIdentityChangedError();
      }
      return generateAdminToolSummaryTemplate(toolId, signal);
    },
  });
}

export function useGenerateAdminToolResultSummaryTemplateMutation(
  toolId: string,
) {
  return useMutation({
    mutationFn: ({
      identityEpoch,
      signal,
    }: {
      identityEpoch: number;
      signal?: AbortSignal;
    }) => {
      if (!isAuthIdentityCurrent(identityEpoch)) {
        throw authIdentityChangedError();
      }
      return generateAdminToolResultSummaryTemplate(toolId, signal);
    },
  });
}

function useBatchToolUpdateMutation<
  TInput,
  TResponse extends { items: AdminTool[] },
>(mutateBatch: (input: TInput) => Promise<TResponse>) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({
      identityEpoch,
      input,
    }: {
      identityEpoch: number;
      input: TInput;
    }) => {
      if (!isAuthIdentityCurrent(identityEpoch)) {
        throw authIdentityChangedError();
      }
      return mutateBatch(input);
    },
    onSuccess: async (result, variables) => {
      if (!isAuthIdentityCurrent(variables.identityEpoch)) {
        return;
      }
      const updatedById = new Map(
        result.items.map((item) => [item.tool_id, item]),
      );
      queryClient.setQueriesData<AdminToolListResponse>(
        { queryKey: adminKeys.toolsAll() },
        (current) =>
          current
            ? {
                ...current,
                items: current.items.map(
                  (tool) => updatedById.get(tool.tool_id) ?? tool,
                ),
              }
            : current,
      );
      await queryClient.invalidateQueries({
        queryKey: adminKeys.toolsAll(),
      });
    },
  });
}

export function useBatchUpdateToolApprovalMutation() {
  return useBatchToolUpdateMutation<
    AdminToolBatchApprovalInput,
    Awaited<ReturnType<typeof batchUpdateAdminToolApproval>>
  >(batchUpdateAdminToolApproval);
}

// ---------------- Subagent 管理 Hooks ----------------

export function useSubagents(query: AdminPageQuery) {
  return useQuery({
    queryKey: adminKeys.subagents(query),
    queryFn: () => listSubagents(query),
  });
}

export function useSubagent(subagentId: string | null) {
  return useQuery({
    queryKey: adminKeys.subagent(subagentId ?? ""),
    queryFn: () => getSubagent(subagentId ?? ""),
    enabled: Boolean(subagentId),
    refetchOnMount: "always",
    staleTime: 0,
  });
}

export function useSubagentAvailableTools(enabled = true) {
  return useQuery({
    enabled,
    queryKey: adminKeys.subagentAvailableTools(),
    queryFn: listSubagentAvailableTools,
  });
}

/** 仅 super_admin 按需读取活跃企业部门列表，避免非超管或未展开部门选择时触发 403。 */
export function useAdminOrgDepartments(
  enabled = true,
  includeArchived = false,
) {
  return useQuery({
    enabled,
    queryFn: () => listAdminOrgDepartments(includeArchived),
    queryKey: adminKeys.orgDepartments(includeArchived),
  });
}

export function useCreateSubagentMutation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({
      input,
      identityEpoch,
    }: {
      input: SubagentCreateInput;
      identityEpoch: number;
    }) => {
      if (!isAuthIdentityCurrent(identityEpoch)) {
        throw authIdentityChangedError();
      }
      return createSubagent(input);
    },
    onSuccess: async (created, variables) => {
      if (!isAuthIdentityCurrent(variables.identityEpoch)) {
        return;
      }
      queryClient.setQueryData(adminKeys.subagent(created.id), created);
      await queryClient.invalidateQueries({
        queryKey: adminKeys.subagentsAll(),
      });
    },
  });
}

export function useUpdateSubagentMutation(subagentId: string) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({
      input,
      identityEpoch,
    }: {
      input: SubagentUpdateInput;
      identityEpoch: number;
    }) => {
      if (!isAuthIdentityCurrent(identityEpoch)) {
        throw authIdentityChangedError();
      }
      return updateSubagent(subagentId, input);
    },
    onSuccess: async (updated, variables) => {
      if (!isAuthIdentityCurrent(variables.identityEpoch)) {
        return;
      }
      queryClient.setQueryData(adminKeys.subagent(updated.id), updated);
      await queryClient.invalidateQueries({
        queryKey: adminKeys.subagentsAll(),
      });
    },
  });
}

export function useSetSubagentEnabledMutation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({
      subagentId,
      enabled,
      identityEpoch,
    }: {
      subagentId: string;
      enabled: boolean;
      identityEpoch: number;
    }) => {
      if (!isAuthIdentityCurrent(identityEpoch)) {
        throw authIdentityChangedError();
      }
      return setSubagentEnabled(subagentId, enabled);
    },
    onSuccess: async (updated, variables) => {
      if (!isAuthIdentityCurrent(variables.identityEpoch)) {
        return;
      }
      queryClient.setQueryData(adminKeys.subagent(updated.id), updated);
      await queryClient.invalidateQueries({
        queryKey: adminKeys.subagentsAll(),
      });
    },
  });
}

export function useDeleteSubagentMutation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({
      subagentId,
      identityEpoch,
    }: {
      subagentId: string;
      identityEpoch: number;
    }) => {
      if (!isAuthIdentityCurrent(identityEpoch)) {
        throw authIdentityChangedError();
      }
      return deleteSubagent(subagentId);
    },
    onSuccess: async (_data, variables) => {
      if (!isAuthIdentityCurrent(variables.identityEpoch)) {
        return;
      }
      queryClient.removeQueries({
        queryKey: adminKeys.subagent(variables.subagentId),
      });
      await queryClient.invalidateQueries({
        queryKey: adminKeys.subagentsAll(),
      });
    },
  });
}
