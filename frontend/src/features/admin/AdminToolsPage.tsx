import { Pencil } from "lucide-react";
import { useEffect, useMemo, useState } from "react";
import { useSearchParams } from "react-router-dom";

import { getAuthIdentityEpoch } from "../../shared/api/client";
import { parsePage } from "../../shared/lib/pagination";
import {
  ADMIN_CARD_CLASS,
  ADMIN_CARD_LIST_CLASS,
  ADMIN_CODE_VALUE_CLASS,
  ADMIN_DATA_COUNT_CLASS,
  ADMIN_DETAIL_GRID_CLASS,
  ADMIN_DETAIL_WIDE_CLASS,
  ADMIN_SECTION_CLASS,
  ADMIN_SECTION_HEADING_CLASS,
  ADMIN_TITLE_LINE_CLASS,
  Badge,
  Button,
  Checkbox,
  InlineAlert,
  NOTICE_BRAND_CLASS,
  PAGE_DESC_CLASS,
  PAGE_HEADING_CLASS,
  PAGE_HEADING_COPY_CLASS,
  PAGE_LOADING_CLASS,
  PAGE_SHELL_CLASS,
  PAGE_TITLE_CLASS,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  Switch,
  TEXT_BUTTON_CLASS,
  cn,
} from "../../shared/ui";
import { EmptyState } from "../../shared/ui/EmptyState";
import { AdminPagination, lastPageNumber } from "./AdminPagination";
import { ToolMetadataDialog } from "./ToolMetadataDialog";
import { adminErrorMessage } from "./errorMessages";
import {
  useAdminTools,
  useAllMcpServers,
  useBatchUpdateToolApprovalMutation,
  useBatchUpdateToolMainAgentBindingMutation,
  useUpdateToolApprovalForRow,
  useUpdateToolMainAgentBindingForRow,
} from "./hooks";
import type { AdminTool } from "./model";

const PAGE_SIZE = 20;
const ALL_SERVERS_VALUE = "__all__";

export function AdminToolsPage() {
  const [searchParams, setSearchParams] = useSearchParams();
  const page = parsePage(searchParams.get("page"));
  const serverId = searchParams.get("server_id")?.trim() || undefined;
  const tools = useAdminTools({ page, pageSize: PAGE_SIZE, serverId });
  const mcpServers = useAllMcpServers();
  const policy = useUpdateToolApprovalForRow();
  const mainAgentBinding = useUpdateToolMainAgentBindingForRow();
  const batchMutation = useBatchUpdateToolApprovalMutation();
  const batchMainAgentMutation = useBatchUpdateToolMainAgentBindingMutation();
  const [selectedToolIds, setSelectedToolIds] = useState<string[]>([]);
  const [batchError, setBatchError] = useState<string | null>(null);
  const [editingToolId, setEditingToolId] = useState<string | null>(null);

  const lastPage = tools.isSuccess
    ? lastPageNumber(tools.data.total, tools.data.page_size)
    : 1;

  useEffect(() => {
    if (tools.isSuccess && page > lastPage) {
      const next: Record<string, string> = {};
      if (lastPage > 1) {
        next.page = String(lastPage);
      }
      if (serverId) {
        next.server_id = serverId;
      }
      setSearchParams(next, { replace: true });
    }
  }, [lastPage, page, serverId, setSearchParams, tools.isSuccess]);

  // 翻页或列表刷新后仅保留当前页仍存在的 tool_id，避免跨页或已删除项误入批量提交。
  const currentPageIds = useMemo(
    () => (tools.data?.items ?? []).map((item) => item.tool_id),
    [tools.data?.items],
  );
  const visibleSelectedIds = useMemo(() => {
    const validSet = new Set(currentPageIds);
    return selectedToolIds.filter((id) => validSet.has(id));
  }, [currentPageIds, selectedToolIds]);

  const allSelected =
    currentPageIds.length > 0 &&
    visibleSelectedIds.length === currentPageIds.length;
  const someSelected =
    visibleSelectedIds.length > 0 &&
    visibleSelectedIds.length < currentPageIds.length;

  const editingTool: AdminTool | null =
    tools.data?.items.find((item) => item.tool_id === editingToolId) ?? null;

  const controlsLocked =
    policy.isPending ||
    mainAgentBinding.isPending ||
    batchMutation.isPending ||
    batchMainAgentMutation.isPending;

  const goToPage = (nextPage: number) => {
    setSelectedToolIds([]);
    policy.reset();
    mainAgentBinding.reset();
    setBatchError(null);
    const next: Record<string, string> = {};
    if (nextPage > 1) {
      next.page = String(nextPage);
    }
    if (serverId) {
      next.server_id = serverId;
    }
    setSearchParams(next, { replace: true });
  };

  const handleServerFilterChange = (nextValue: string) => {
    setSelectedToolIds([]);
    policy.reset();
    mainAgentBinding.reset();
    setBatchError(null);
    if (nextValue === ALL_SERVERS_VALUE) {
      setSearchParams({}, { replace: true });
    } else {
      setSearchParams({ server_id: nextValue }, { replace: true });
    }
  };

  const toggleSelectAll = () => {
    setBatchError(null);
    if (allSelected) {
      setSelectedToolIds([]);
    } else {
      setSelectedToolIds(currentPageIds);
    }
  };

  const toggleSelectTool = (toolId: string) => {
    setBatchError(null);
    setSelectedToolIds((current) =>
      current.includes(toolId)
        ? current.filter((id) => id !== toolId)
        : [...current, toolId],
    );
  };

  const handleToggleApproval = (tool: AdminTool) => {
    mainAgentBinding.reset();
    setBatchError(null);
    policy.update(tool);
  };

  const handleToggleMainAgentBinding = (tool: AdminTool) => {
    policy.reset();
    setBatchError(null);
    mainAgentBinding.update(tool);
  };

  const handleBatchApproval = async (requiresApproval: boolean) => {
    if (visibleSelectedIds.length === 0 || controlsLocked) {
      return;
    }
    policy.reset();
    mainAgentBinding.reset();
    setBatchError(null);
    try {
      await batchMutation.mutateAsync({
        identityEpoch: getAuthIdentityEpoch(),
        input: {
          requires_approval: requiresApproval,
          tool_ids: visibleSelectedIds,
        },
      });
      setSelectedToolIds([]);
    } catch (error) {
      setBatchError(adminErrorMessage(error));
    }
  };

  const handleBatchMainAgentBinding = async (boundToMainAgent: boolean) => {
    if (visibleSelectedIds.length === 0 || controlsLocked) {
      return;
    }
    policy.reset();
    mainAgentBinding.reset();
    setBatchError(null);
    try {
      await batchMainAgentMutation.mutateAsync({
        identityEpoch: getAuthIdentityEpoch(),
        input: {
          bound_to_main_agent: boundToMainAgent,
          tool_ids: visibleSelectedIds,
        },
      });
      setSelectedToolIds([]);
    } catch (error) {
      setBatchError(adminErrorMessage(error));
    }
  };

  const availableServers = mcpServers.data?.items ?? [];
  const hasUnknownSelectedServer = Boolean(
    serverId && !availableServers.some((server) => server.id === serverId),
  );

  return (
    <div className={cn(PAGE_SHELL_CLASS, "min-w-0")}>
      <header className={PAGE_HEADING_CLASS}>
        <div className={PAGE_HEADING_COPY_CLASS}>
          <h1 className={PAGE_TITLE_CLASS}>工具管理</h1>
          <p className={PAGE_DESC_CLASS}>
            管理后端已注册 MCP 工具的主 Agent 绑定关系、审批开关、批量策略与业务展示信息。
          </p>
        </div>
      </header>

      {tools.isPending ? (
        <div className={PAGE_LOADING_CLASS} role="status">
          正在读取 MCP 工具目录…
        </div>
      ) : tools.isError ? (
        <InlineAlert
          action={
            <button
              className={TEXT_BUTTON_CLASS}
              onClick={() => void tools.refetch()}
              type="button"
            >
              重试
            </button>
          }
          size="compact"
          variant="danger"
        >
          {adminErrorMessage(tools.error)}
        </InlineAlert>
      ) : tools.data.items.length === 0 && page === 1 && !serverId ? (
        <EmptyState
          description="工具只会由后端在 MCP Server 创建或完整替换并成功发现后注册。当前没有可管理的工具。"
          icon="tools"
          title="还没有已注册工具"
        />
      ) : (
        <section
          aria-labelledby="admin-tool-list-title"
          className={ADMIN_SECTION_CLASS}
        >
          <header className={ADMIN_SECTION_HEADING_CLASS}>
            <div>
              <h2 id="admin-tool-list-title">工具目录</h2>
            </div>
            <div className="flex flex-wrap items-center gap-3">
              <div className="w-56 max-w-full">
                <Select
                  onValueChange={handleServerFilterChange}
                  value={serverId ?? ALL_SERVERS_VALUE}
                >
                  <SelectTrigger aria-label="按 MCP 服务筛选" className="h-8 text-xs">
                    <SelectValue placeholder="全部 MCP 服务" />
                  </SelectTrigger>
                  <SelectContent>
                    <SelectItem value={ALL_SERVERS_VALUE}>全部 MCP 服务</SelectItem>
                    {hasUnknownSelectedServer && serverId ? (
                      <SelectItem value={serverId}>
                        {`未匹配服务（${serverId}）`}
                      </SelectItem>
                    ) : null}
                    {availableServers.map((server) => (
                      <SelectItem key={server.id} value={server.id}>
                        {server.name}
                      </SelectItem>
                    ))}
                  </SelectContent>
                </Select>
              </div>
              <span className={ADMIN_DATA_COUNT_CLASS}>
                后端返回 {tools.data.total} 个工具
              </span>
            </div>
          </header>

          {mcpServers.isError ? (
            <div className="mb-3">
              <InlineAlert
                action={
                  <button
                    className={TEXT_BUTTON_CLASS}
                    onClick={() => void mcpServers.refetch()}
                    type="button"
                  >
                    重试
                  </button>
                }
                size="compact"
                variant="warning"
              >
                {`MCP 服务筛选列表加载失败，当前仅支持查看全部服务或按 URL 条件筛选。${adminErrorMessage(mcpServers.error)}`}
              </InlineAlert>
            </div>
          ) : null}

          {/* 批量选择与原子治理工具栏 */}
          <div className="mb-3.5 flex flex-wrap items-center justify-between gap-2.5 rounded-[10px] border border-border-default bg-subtle px-3 py-2.5">
            <div className="flex flex-wrap items-center gap-3">
              <label className="inline-flex cursor-pointer items-center gap-2 text-xs font-medium text-text-primary">
                <Checkbox
                  aria-label="全选当前页工具"
                  checked={
                    allSelected ? true : someSelected ? "indeterminate" : false
                  }
                  disabled={controlsLocked || currentPageIds.length === 0}
                  onCheckedChange={toggleSelectAll}
                />
                <span>全选当前页</span>
              </label>
              <span className="text-xs text-text-secondary">
                已选 {visibleSelectedIds.length} 项
              </span>
            </div>
            <div className="flex flex-wrap items-center gap-2">
              <Button
                disabled={visibleSelectedIds.length === 0 || controlsLocked}
                onClick={() => void handleBatchMainAgentBinding(true)}
                size="sm"
                type="button"
                variant="outline"
              >
                批量绑定主 Agent
              </Button>
              <Button
                disabled={visibleSelectedIds.length === 0 || controlsLocked}
                onClick={() => void handleBatchMainAgentBinding(false)}
                size="sm"
                type="button"
                variant="outline"
              >
                批量解绑主 Agent
              </Button>
              <Button
                disabled={visibleSelectedIds.length === 0 || controlsLocked}
                onClick={() => void handleBatchApproval(true)}
                size="sm"
                type="button"
                variant="outline"
              >
                批量开启审批
              </Button>
              <Button
                disabled={visibleSelectedIds.length === 0 || controlsLocked}
                onClick={() => void handleBatchApproval(false)}
                size="sm"
                type="button"
                variant="outline"
              >
                批量关闭审批
              </Button>
            </div>
          </div>

          {policy.error ? (
            <div className="mb-4">
              <InlineAlert size="compact" variant="danger">
                {`审批策略保存失败，界面已恢复服务端原状态。${adminErrorMessage(policy.error)}`}
              </InlineAlert>
            </div>
          ) : mainAgentBinding.error ? (
            <div className="mb-4">
              <InlineAlert size="compact" variant="danger">
                {`主 Agent 绑定保存失败，界面已恢复服务端原状态。${adminErrorMessage(mainAgentBinding.error)}`}
              </InlineAlert>
            </div>
          ) : batchError ? (
            <div className="mb-4">
              <InlineAlert size="compact" variant="danger">
                {`批量操作保存失败。${batchError}`}
              </InlineAlert>
            </div>
          ) : policy.isPending || mainAgentBinding.isPending ? (
            <p className={cn(NOTICE_BRAND_CLASS, "mb-3")} role="status">
              正在逐项保存工具配置，其他开关暂时锁定…
            </p>
          ) : batchMutation.isPending || batchMainAgentMutation.isPending ? (
            <p className={cn(NOTICE_BRAND_CLASS, "mb-3")} role="status">
              正在批量保存工具配置，控件暂时锁定…
            </p>
          ) : null}

          {tools.data.items.length === 0 ? (
            <EmptyState
              action={
                <Button
                  onClick={() => handleServerFilterChange(ALL_SERVERS_VALUE)}
                  size="sm"
                  type="button"
                  variant="outline"
                >
                  查看全部服务
                </Button>
              }
              description="当前筛选的 MCP 服务下没有已注册工具。"
              icon="tools"
              title="没有匹配的工具"
            />
          ) : (
            <ul className={ADMIN_CARD_LIST_CLASS}>
            {tools.data.items.map((tool) => {
              const selected = visibleSelectedIds.includes(tool.tool_id);
              const paramLabelEntries = Object.entries(
                tool.parameter_labels ?? {},
              );
              const resultLabelEntries = Object.entries(
                tool.result_labels ?? {},
              );

              return (
                <li
                  className={cn(
                    ADMIN_CARD_CLASS,
                    "flex flex-col items-start justify-between gap-4 sm:flex-row lg:gap-6",
                    selected && "border-brand-border",
                  )}
                  key={tool.tool_id}
                >
                  <div className="flex min-w-0 flex-1 items-start gap-3">
                    <div className="pt-1">
                      <Checkbox
                        aria-label={`选择工具：${tool.function_name}`}
                        checked={selected}
                        disabled={controlsLocked}
                        onCheckedChange={() => toggleSelectTool(tool.tool_id)}
                      />
                    </div>
                    <div className="min-w-0 flex-1">
                      <div className={ADMIN_TITLE_LINE_CLASS}>
                        <h3>{tool.function_name}</h3>
                        {tool.display_name?.trim() ? (
                          <Badge variant="brand">
                            {tool.display_name.trim()}
                          </Badge>
                        ) : null}
                        <Badge
                          className="rounded-full"
                          variant={tool.bound_to_main_agent ? "brand" : "neutral"}
                        >
                          {tool.bound_to_main_agent
                            ? "已绑定主 Agent"
                            : "未绑定主 Agent"}
                        </Badge>
                        <Badge
                          className="rounded-full"
                          variant={tool.requires_approval ? "warning" : "success"}
                        >
                          {tool.requires_approval ? "需要审批" : "无需审批"}
                        </Badge>
                        <Badge
                          className="rounded-full"
                          variant={
                            tool.side_effect_level === "READ_ONLY"
                              ? "info"
                              : tool.side_effect_level === "WRITE"
                                ? "danger"
                                : "neutral"
                          }
                        >
                          {tool.side_effect_level === "READ_ONLY"
                            ? "只读"
                            : tool.side_effect_level === "WRITE"
                              ? "写操作"
                              : "未标注"}
                        </Badge>
                      </div>
                      <p className="mt-[7px] max-w-[760px] text-sm leading-[1.65] text-text-secondary [overflow-wrap:anywhere]">
                        {tool.description || "后端未提供工具说明"}
                      </p>
                      <dl
                        className={cn(
                          ADMIN_DETAIL_GRID_CLASS,
                          "sm:grid-cols-1 lg:grid-cols-3",
                        )}
                      >
                        <div>
                          <dt>Tool ID</dt>
                          <dd className={ADMIN_CODE_VALUE_CLASS}>
                            {tool.tool_id}
                          </dd>
                        </div>
                        <div>
                          <dt>来源 Server</dt>
                          <dd className={ADMIN_CODE_VALUE_CLASS}>
                            {tool.server_id}
                          </dd>
                        </div>
                        <div>
                          <dt>远端名称</dt>
                          <dd className={ADMIN_CODE_VALUE_CLASS}>
                            {tool.remote_name}
                          </dd>
                        </div>
                        {tool.approval_summary_template?.trim() ? (
                          <div className={ADMIN_DETAIL_WIDE_CLASS}>
                            <dt>审批摘要模板</dt>
                            <dd className="[overflow-wrap:anywhere]">
                              {tool.approval_summary_template.trim()}
                            </dd>
                          </div>
                        ) : null}
                        {paramLabelEntries.length > 0 ? (
                          <div className={ADMIN_DETAIL_WIDE_CLASS}>
                            <dt>参数中文标签</dt>
                            <dd className="[overflow-wrap:anywhere]">
                              {paramLabelEntries
                                .map(([key, label]) => `${key}: ${label}`)
                                .join("、")}
                            </dd>
                          </div>
                        ) : null}
                        {tool.result_summary_template?.trim() ? (
                          <div className={ADMIN_DETAIL_WIDE_CLASS}>
                            <dt>结果摘要模板</dt>
                            <dd className="[overflow-wrap:anywhere]">
                              {tool.result_summary_template.trim()}
                            </dd>
                          </div>
                        ) : null}
                        {resultLabelEntries.length > 0 ? (
                          <div className={ADMIN_DETAIL_WIDE_CLASS}>
                            <dt>可展示结果字段</dt>
                            <dd className="[overflow-wrap:anywhere]">
                              {resultLabelEntries
                                .map(([key, label]) => `${key}: ${label}`)
                                .join("、")}
                            </dd>
                          </div>
                        ) : null}
                      </dl>
                    </div>
                  </div>

                  <div className="flex w-full shrink-0 flex-wrap items-center justify-end gap-2.5 border-t border-border-subtle pt-2.5 sm:w-auto sm:flex-col sm:items-end sm:border-t-0 sm:pt-0.5">
                    <div className="flex items-center gap-2 sm:flex-col sm:items-end sm:gap-1">
                      <Switch
                        aria-label={`${tool.function_name} 绑定主 Agent`}
                        checked={tool.bound_to_main_agent}
                        disabled={controlsLocked}
                        onCheckedChange={() => handleToggleMainAgentBinding(tool)}
                      />
                      <small className="text-xs text-text-tertiary">
                        {mainAgentBinding.isPending &&
                        mainAgentBinding.pendingToolId === tool.tool_id
                          ? "正在保存"
                          : "绑定主 Agent"}
                      </small>
                    </div>
                    <div className="flex items-center gap-2 sm:flex-col sm:items-end sm:gap-1">
                      <Switch
                        aria-label={`${tool.function_name} 需要审批`}
                        checked={tool.requires_approval}
                        disabled={controlsLocked}
                        onCheckedChange={() => handleToggleApproval(tool)}
                      />
                      <small className="text-xs text-text-tertiary">
                        {policy.isPending &&
                        policy.pendingToolId === tool.tool_id
                          ? "正在保存"
                          : "管理员审批策略"}
                      </small>
                    </div>
                    <Button
                      aria-label={`编辑业务展示：${tool.function_name}`}
                      disabled={controlsLocked}
                      onClick={() => setEditingToolId(tool.tool_id)}
                      size="sm"
                      type="button"
                      variant="outline"
                    >
                      <Pencil
                        aria-hidden="true"
                        focusable="false"
                        size={14}
                        strokeWidth={1.7}
                      />
                      编辑业务展示
                    </Button>
                  </div>
                </li>
              );
            })}
          </ul>
          )}

          <AdminPagination
            label="MCP 工具分页"
            onPageChange={goToPage}
            page={page}
            pageSize={tools.data.page_size}
            total={tools.data.total}
          />
        </section>
      )}

      {editingTool ? (
        <ToolMetadataDialog
          onClose={() => setEditingToolId(null)}
          open
          tool={editingTool}
        />
      ) : null}
    </div>
  );
}
