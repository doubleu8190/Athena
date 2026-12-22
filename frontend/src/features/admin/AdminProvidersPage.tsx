import { ArrowRight, Pencil, Plus, RefreshCw, Trash2 } from "lucide-react";
import { useState } from "react";
import { Link } from "react-router-dom";

import { formatDateTime } from "../../shared/lib/format";
import {
  ADMIN_CARD_ACTIONS_CLASS,
  ADMIN_CARD_CLASS,
  ADMIN_CARD_HEADING_CLASS,
  ADMIN_CARD_LIST_CLASS,
  ADMIN_CODE_LINE_CLASS,
  ADMIN_CODE_VALUE_CLASS,
  ADMIN_DATA_COUNT_CLASS,
  ADMIN_DETAIL_GRID_CLASS,
  ADMIN_DETAIL_WIDE_CLASS,
  ADMIN_MUTED_CLASS,
  ADMIN_SECTION_CLASS,
  ADMIN_SECTION_HEADING_CLASS,
  ADMIN_TITLE_LINE_CLASS,
  Badge,
  Button,
  InlineAlert,
  PAGE_DESC_CLASS,
  PAGE_HEADING_CLASS,
  PAGE_HEADING_COPY_CLASS,
  PAGE_LOADING_CLASS,
  PAGE_SHELL_CLASS,
  PAGE_TITLE_CLASS,
  TEXT_BUTTON_CLASS,
  cn,
} from "../../shared/ui";
import { EmptyState } from "../../shared/ui/EmptyState";
import {
  DeleteProviderDialog,
  ProviderCreateDialog,
  ProviderEditDialog,
} from "./ProviderDialogs";
import {
  adminErrorMessage,
  isCatalogUnsupportedError,
  providerSyncErrorMessage,
} from "./errorMessages";
import {
  useLlmProviderDrivers,
  useLlmProviders,
  useSetLlmProviderEnabledMutation,
  useSyncLlmProviderModelsMutation,
} from "./hooks";
import type { LlmProvider, LlmProviderCreateResponse } from "./model";

interface FeedbackState {
  message: string;
  showModelsLink?: boolean;
  variant: "success" | "warning" | "danger";
}

function formatSyncSummaryMessage(
  providerName: string,
  summary: {
    added_count: number;
    error: string | null;
    fetched_count: number;
    missing_count: number;
    status: "success" | "failed";
    updated_count: number;
  },
): FeedbackState {
  if (summary.status === "failed") {
    const isCatalogUnsupported =
      summary.error === "llm_provider_catalog_unsupported";
    return {
      message: isCatalogUnsupported
        ? `「${providerName}」当前驱动不支持自动拉取模型目录，请前往「模型与压缩策略」手动添加模型。`
        : `「${providerName}」同步模型目录失败：${providerSyncErrorMessage(summary.error)}`,
      showModelsLink: isCatalogUnsupported,
      variant: isCatalogUnsupported ? "warning" : "danger",
    };
  }
  return {
    message: `「${providerName}」同步完成：拉取 ${summary.fetched_count} 个，新增 ${summary.added_count} 个，更新 ${summary.updated_count} 个，上游下线 ${summary.missing_count} 个。`,
    showModelsLink: summary.added_count > 0,
    variant: "success",
  };
}

export function AdminProvidersPage() {
  const driversQuery = useLlmProviderDrivers();
  const providersQuery = useLlmProviders();
  const enabledMutation = useSetLlmProviderEnabledMutation();
  const syncMutation = useSyncLlmProviderModelsMutation();

  const [createOpen, setCreateOpen] = useState(false);
  const [editingProviderId, setEditingProviderId] = useState<string | null>(
    null,
  );
  const [deleteTargetId, setDeleteTargetId] = useState<string | null>(null);
  const [feedback, setFeedback] = useState<FeedbackState | null>(null);

  const drivers = driversQuery.data?.items ?? [];
  const providers = providersQuery.data?.items ?? [];
  const editingProvider =
    providers.find((item) => item.id === editingProviderId) ?? null;
  const deleteTarget =
    providers.find((item) => item.id === deleteTargetId) ?? null;

  const actionPending = enabledMutation.isPending || syncMutation.isPending;

  const handleCreated = (response: LlmProviderCreateResponse) => {
    if (response.sync_summary) {
      setFeedback(
        formatSyncSummaryMessage(response.provider.name, response.sync_summary),
      );
    } else {
      setFeedback({
        message: `已注册供应商「${response.provider.name}」。`,
        showModelsLink: true,
        variant: "success",
      });
    }
  };

  const handleEnabledChange = async (provider: LlmProvider) => {
    setFeedback(null);
    try {
      await enabledMutation.mutateAsync({
        enabled: !provider.enabled,
        providerId: provider.id,
      });
    } catch (error) {
      setFeedback({
        message: adminErrorMessage(error),
        variant: "danger",
      });
    }
  };

  const handleSync = async (provider: LlmProvider) => {
    setFeedback(null);
    try {
      const summary = await syncMutation.mutateAsync(provider.id);
      setFeedback(formatSyncSummaryMessage(provider.name, summary));
    } catch (error) {
      const unsupported = isCatalogUnsupportedError(error);
      setFeedback({
        message: adminErrorMessage(error),
        showModelsLink: unsupported,
        variant: unsupported ? "warning" : "danger",
      });
    }
  };

  return (
    <div className={cn(PAGE_SHELL_CLASS, "min-w-0")}>
      <header className={PAGE_HEADING_CLASS}>
        <div className={PAGE_HEADING_COPY_CLASS}>
          <h1 className={PAGE_TITLE_CLASS}>LLM 供应商</h1>
          <p className={PAGE_DESC_CLASS}>
            集中管理上游模型供应商驱动、API Key 凭据与服务端点，支持自动同步上游模型目录。
          </p>
        </div>
        <Button
          disabled={drivers.length === 0}
          onClick={() => setCreateOpen(true)}
          type="button"
          variant="primary"
        >
          <Plus
            aria-hidden="true"
            focusable="false"
            size={14}
            strokeWidth={1.7}
          />
          注册供应商
        </Button>
      </header>

      {feedback ? (
        <div className="mb-4">
          <InlineAlert
            action={
              feedback.showModelsLink ? (
                <Link
                  className={cn(TEXT_BUTTON_CLASS, "inline-flex items-center gap-1")}
                  to="/admin/models"
                >
                  前往模型管理
                  <ArrowRight aria-hidden="true" size={13} />
                </Link>
              ) : (
                <button
                  className={TEXT_BUTTON_CLASS}
                  onClick={() => {
                    setFeedback(null);
                    void providersQuery.refetch();
                  }}
                  type="button"
                >
                  关闭
                </button>
              )
            }
            size="compact"
            variant={feedback.variant}
          >
            {feedback.message}
          </InlineAlert>
        </div>
      ) : null}

      <section
        aria-labelledby="llm-provider-list-title"
        className={ADMIN_SECTION_CLASS}
      >
        <header className={ADMIN_SECTION_HEADING_CLASS}>
          <div>
            <h2 id="llm-provider-list-title">已注册供应商</h2>
          </div>
          {providersQuery.isSuccess ? (
            <span className={ADMIN_DATA_COUNT_CLASS}>
              共 {providers.length} 个供应商
            </span>
          ) : null}
        </header>

        {providersQuery.isPending ? (
          <div className={PAGE_LOADING_CLASS} role="status">
            正在读取 LLM 供应商…
          </div>
        ) : providersQuery.isError ? (
          <InlineAlert
            action={
              <button
                className={TEXT_BUTTON_CLASS}
                onClick={() => void providersQuery.refetch()}
                type="button"
              >
                重试
              </button>
            }
            size="compact"
            variant="danger"
          >
            {adminErrorMessage(providersQuery.error)}
          </InlineAlert>
        ) : providers.length === 0 ? (
          <EmptyState
            action={
              <Button
                disabled={drivers.length === 0}
                onClick={() => setCreateOpen(true)}
                type="button"
                variant="primary"
              >
                注册第一个供应商
              </Button>
            }
            description="注册供应商后，可自动同步或手动添加该供应商下的模型配置。"
            icon="sliders"
            title="还没有已注册的 LLM 供应商"
          />
        ) : (
          <ul className={ADMIN_CARD_LIST_CLASS}>
            {providers.map((provider) => {
              const syncingThis =
                syncMutation.isPending &&
                syncMutation.variables === provider.id;
              return (
                <li className={ADMIN_CARD_CLASS} key={provider.id}>
                  <div className={ADMIN_CARD_HEADING_CLASS}>
                    <div className="min-w-0">
                      <div className={ADMIN_TITLE_LINE_CLASS}>
                        <h3>{provider.name}</h3>
                        <Badge
                          className="rounded-full"
                          variant={provider.enabled ? "success" : "neutral"}
                        >
                          {provider.enabled ? "已启用" : "已停用"}
                        </Badge>
                        <Badge variant="info">
                          {provider.driver_display_name}
                        </Badge>
                        <Badge className="rounded-full" variant="neutral">
                          v{provider.version}
                        </Badge>
                      </div>
                      <p className={ADMIN_CODE_LINE_CLASS}>
                        驱动：{provider.driver_key} · 已启用{" "}
                        {provider.enabled_models} / 共 {provider.total_models}{" "}
                        个模型
                      </p>
                    </div>
                    <Link
                      className={cn(
                        TEXT_BUTTON_CLASS,
                        "inline-flex shrink-0 items-center gap-1 self-start text-xs",
                      )}
                      to={`/admin/models?provider_id=${encodeURIComponent(provider.id)}`}
                    >
                      查看模型
                      <ArrowRight aria-hidden="true" size={13} />
                    </Link>
                  </div>

                  <dl className={ADMIN_DETAIL_GRID_CLASS}>
                    <div className={ADMIN_DETAIL_WIDE_CLASS}>
                      <dt>HTTPS Base URL</dt>
                      <dd className={ADMIN_CODE_VALUE_CLASS}>
                        {provider.base_url ?? "使用驱动默认值"}
                      </dd>
                    </div>
                    <div>
                      <dt>API Key 状态</dt>
                      <dd className={ADMIN_CODE_VALUE_CLASS}>已加密保存</dd>
                    </div>
                    <div>
                      <dt>目录同步状态</dt>
                      <dd>
                        {provider.last_sync_status === "success" ? (
                          <span className="text-success">同步成功</span>
                        ) : provider.last_sync_status === "failed" ? (
                          provider.last_sync_error ===
                          "llm_provider_catalog_unsupported" ? (
                            <span className="text-warning">
                              该供应商未提供模型目录接口，请手动添加模型
                            </span>
                          ) : (
                            <span className="text-danger">
                              同步失败
                              {provider.last_sync_error
                                ? `（${providerSyncErrorMessage(provider.last_sync_error)}）`
                                : ""}
                            </span>
                          )
                        ) : (
                          <span className={ADMIN_MUTED_CLASS}>尚未同步</span>
                        )}
                      </dd>
                    </div>
                    <div>
                      <dt>最近同步时间</dt>
                      <dd>
                        {provider.last_synced_at
                          ? formatDateTime(provider.last_synced_at)
                          : "—"}
                      </dd>
                    </div>
                    <div>
                      <dt>创建时间</dt>
                      <dd>{formatDateTime(provider.created_at)}</dd>
                    </div>
                  </dl>

                  <footer className={cn(ADMIN_CARD_ACTIONS_CLASS, "flex-wrap")}>
                    <Button
                      aria-label={`同步模型：${provider.name}`}
                      disabled={actionPending || !provider.enabled}
                      onClick={() => void handleSync(provider)}
                      size="sm"
                      type="button"
                      variant="outline"
                    >
                      <RefreshCw
                        aria-hidden="true"
                        className={cn(syncingThis && "animate-spin")}
                        focusable="false"
                        size={14}
                        strokeWidth={1.7}
                      />
                      {syncingThis ? "正在同步…" : "同步模型"}
                    </Button>
                    <Button
                      aria-label={`编辑供应商：${provider.name}`}
                      disabled={actionPending}
                      onClick={() => setEditingProviderId(provider.id)}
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
                      编辑 / 轮换 Key
                    </Button>
                    <Button
                      disabled={actionPending}
                      onClick={() => void handleEnabledChange(provider)}
                      size="sm"
                      type="button"
                      variant="outline"
                    >
                      {enabledMutation.isPending &&
                      enabledMutation.variables?.providerId === provider.id
                        ? "正在保存…"
                        : provider.enabled
                          ? "停用供应商"
                          : "启用供应商"}
                    </Button>
                    <Button
                      aria-label={`删除供应商：${provider.name}`}
                      disabled={actionPending}
                      onClick={() => setDeleteTargetId(provider.id)}
                      size="sm"
                      type="button"
                      variant="danger-outline"
                    >
                      <Trash2
                        aria-hidden="true"
                        focusable="false"
                        size={14}
                        strokeWidth={1.7}
                      />
                      删除
                    </Button>
                  </footer>
                </li>
              );
            })}
          </ul>
        )}
      </section>

      <ProviderCreateDialog
        drivers={drivers}
        onClose={() => setCreateOpen(false)}
        onCreated={handleCreated}
        open={createOpen}
      />
      {editingProvider ? (
        <ProviderEditDialog
          drivers={drivers}
          onClose={() => setEditingProviderId(null)}
          onRefreshProviders={() => providersQuery.refetch()}
          open
          provider={editingProvider}
        />
      ) : null}
      {deleteTarget ? (
        <DeleteProviderDialog
          onClose={() => setDeleteTargetId(null)}
          open
          provider={deleteTarget}
        />
      ) : null}
    </div>
  );
}
