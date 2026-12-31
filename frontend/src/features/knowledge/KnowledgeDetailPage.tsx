import {
  BookText,
  ChevronRight,
  Eye,
  FileImage,
  FileSpreadsheet,
  FileText,
  History,
  MoreHorizontal,
  Pencil,
  Plus,
  Search,
  Trash2,
  Upload,
  X,
} from "lucide-react";
import { useEffect, useState } from "react";
import { Link, useParams, useSearchParams } from "react-router-dom";

import { formatBytes, formatDateTime } from "../../shared/lib/format";
import { parsePage } from "../../shared/lib/pagination";
import {
  Badge,
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
  ICON_BUTTON_CLASS,
  ICON_BUTTON_DANGER_CLASS,
  InlineAlert,
  Input,
  PAGE_LOADING_CLASS,
  PAGE_SHELL_CLASS,
  SURFACE_CARD_CLASS,
  TEXT_BUTTON_CLASS,
  Tabs,
  TabsList,
  TabsTrigger,
  VisibilityBadge,
  cn,
} from "../../shared/ui";
import { EmptyState } from "../../shared/ui/EmptyState";
import { useAuth } from "../auth/AuthProvider";
import { resolveUserDepartmentName } from "../auth/model";
import {
  DeleteKnowledgeBaseDialog,
  EditKnowledgeBaseDialog,
} from "./KnowledgeBaseDialogs";
import {
  DeleteKnowledgeDocumentDialog,
  KnowledgeIngestDialog,
  RenameKnowledgeDocumentDialog,
  VersionHistoryDialog,
} from "./KnowledgeDocumentDialogs";
import { KnowledgeDocumentPreviewSheet } from "./KnowledgeDocumentPreviewSheet";
import {
  KnowledgePagination,
  totalPageCount,
} from "./KnowledgePagination";
import {
  isKnowledgeNotFound,
  knowledgeErrorMessage,
  versionErrorMessage,
} from "./errorMessages";
import { formatKnowledgeWarnings } from "./display";
import {
  useKnowledgeBase,
  useKnowledgeDocuments,
  useRetryKnowledgeVersionMutation,
} from "./hooks";
import { KnowledgeSearchDialog } from "./KnowledgeSearchDialog";
import { KnowledgeStateBadge } from "./KnowledgeStateBadge";
import {
  canManageKnowledgeBase,
  countExtraVisibilityGrants,
  formatKnowledgeSourceBadge,
  resolveKnowledgePreviewKind,
  type KnowledgeDocument,
  type KnowledgeDocumentStatusFilter,
  type KnowledgeVersion,
} from "./model";

const PAGE_SIZE = 10;

const STATUS_FILTER_OPTIONS: ReadonlyArray<{
  label: string;
  value: KnowledgeDocumentStatusFilter;
}> = [
  { label: "全部", value: "all" },
  { label: "已就绪", value: "ready" },
  { label: "处理中", value: "in_progress" },
  { label: "失败", value: "failed" },
];

function parseStatusFilter(
  searchParams: URLSearchParams,
): KnowledgeDocumentStatusFilter {
  const raw = searchParams.get("status");
  if (raw === "ready" || raw === "in_progress" || raw === "failed") {
    return raw;
  }
  return "all";
}

function buildDetailSearchParams(
  query: string,
  status: KnowledgeDocumentStatusFilter,
  nextPage: number,
): Record<string, string> {
  const params: Record<string, string> = {};
  const trimmed = query.trim();
  if (trimmed) {
    params.q = trimmed;
  }
  if (status !== "all") {
    params.status = status;
  }
  if (nextPage > 1) {
    params.page = String(nextPage);
  }
  return params;
}

interface DocumentRowProps {
  baseId: string;
  canManage: boolean;
  document: KnowledgeDocument;
  onDelete: (document: KnowledgeDocument) => void;
  onPreview: (document: KnowledgeDocument) => void;
  onRename: (document: KnowledgeDocument) => void;
  onReplace: (document: KnowledgeDocument) => void;
  onVersions: (document: KnowledgeDocument) => void;
}

const DOC_GRID_COLS_CLASS =
  "min-[701px]:grid-cols-[minmax(200px,1.25fr)_minmax(210px,1.25fr)_110px_174px] min-[701px]:gap-2.5 min-[1181px]:grid-cols-[minmax(240px,1.3fr)_minmax(240px,1.35fr)_128px_186px] min-[1181px]:gap-4";

function DocumentRow({
  baseId,
  canManage,
  document,
  onDelete,
  onPreview,
  onRename,
  onReplace,
  onVersions,
}: DocumentRowProps) {
  const retry = useRetryKnowledgeVersionMutation(baseId, document.id);
  const latest = document.latest_version;
  const hasNoVersions = latest === null;
  const canRetry =
    canManage &&
    latest?.status === "failed" &&
    document.pending_version_id === null;
  const activeVersionAvailable = document.active_version_id !== null;
  const effectiveState =
    latest?.status ??
    (document.pending_version_id !== null
      ? "queued"
      : activeVersionAvailable
        ? "ready"
        : null);
  const previewKind = resolveKnowledgePreviewKind(latest, document.title);
  const sourceBadge = formatKnowledgeSourceBadge(latest);
  const SourceIcon =
    previewKind === "image"
      ? FileImage
      : previewKind === "office"
        ? FileSpreadsheet
        : previewKind === "pdf"
          ? FileText
          : BookText;

  return (
    <article
      className={cn(
        "grid grid-cols-[minmax(0,1fr)_auto] items-center gap-x-[13px] gap-y-2.5 border-b border-border-subtle px-[15px] py-3.5 transition-colors hover:bg-subtle min-[701px]:min-h-[76px] min-[701px]:px-[18px] min-[701px]:py-[11px]",
        DOC_GRID_COLS_CLASS,
      )}
    >
      <div className="col-span-full flex min-w-0 items-center gap-2.5 min-[701px]:col-span-1">
        <span
          aria-hidden="true"
          className="grid h-8 w-8 shrink-0 place-items-center rounded-lg border border-brand-border bg-brand-subtle text-brand-hover"
        >
          <SourceIcon
            aria-hidden="true"
            focusable="false"
            size={16}
            strokeWidth={1.7}
          />
        </span>
        <div className="flex min-w-0 flex-col gap-[3px]">
          <button
            className="truncate text-left text-sm font-semibold text-text-primary transition-colors hover:text-brand disabled:cursor-default disabled:hover:text-text-primary"
            disabled={hasNoVersions}
            onClick={() => onPreview(document)}
            title={document.title}
            type="button"
          >
            {document.title}
          </button>
          <div className="flex flex-wrap items-center gap-1.5 text-xs text-text-tertiary">
            {sourceBadge ? (
              <Badge className="px-1.5 py-0 text-[11px]" variant="neutral">
                {sourceBadge}
              </Badge>
            ) : null}
            {latest?.source_size_bytes !== null &&
            latest?.source_size_bytes !== undefined ? (
              <span className="font-mono tabular-nums">
                {formatBytes(latest.source_size_bytes)}
              </span>
            ) : null}
            <span className="min-[701px]:hidden">
              更新于 {formatDateTime(document.updated_at)}
            </span>
          </div>
        </div>
      </div>

      <div
        className="col-span-full flex min-w-0 flex-col items-start gap-1 text-xs leading-[1.55] text-text-tertiary min-[701px]:col-span-1"
        aria-live="polite"
      >
        <KnowledgeStateBadge state={effectiveState} />
        {latest?.status === "ready" ? (
          <span>
            {latest.chunk_count} 个检索片段
            {latest.warnings.length > 0
              ? ` · ${latest.warnings.length} 条警告：${formatKnowledgeWarnings(
                  latest.warnings,
                )}`
              : ""}
          </span>
        ) : null}
        {latest?.status === "failed" ? (
          <span className="text-xs leading-[1.5] text-danger">
            {versionErrorMessage(latest.error_code)}
            {activeVersionAvailable
              ? " 当前检索仍使用上一已就绪版本。"
              : " 当前没有可检索版本。"}
          </span>
        ) : null}
        {latest?.status === "queued" || latest?.status === "processing" ? (
          <span>
            {activeVersionAvailable
              ? "当前仍使用上一已就绪版本。"
              : "处理完成后才可检索。"}
          </span>
        ) : null}
        {hasNoVersions ? <span>后端未返回版本记录。</span> : null}
        {canRetry && latest ? (
          <button
            className={TEXT_BUTTON_CLASS}
            disabled={retry.isPending}
            onClick={() => retry.mutate(latest.id)}
            type="button"
          >
            {retry.isPending ? "正在重试…" : "重试失败版本"}
          </button>
        ) : null}
        {retry.isError ? (
          <span
            className="inline-flex flex-wrap gap-1 text-xs leading-[1.5] text-danger"
            role="alert"
          >
            {knowledgeErrorMessage(retry.error)}
          </span>
        ) : null}
        {retry.isSuccess ? (
          <span className="text-xs text-success" role="status">
            已重新排队
          </span>
        ) : null}
      </div>

      <time
        className="hidden font-mono text-xs leading-[1.55] text-text-tertiary min-[701px]:block"
        dateTime={document.updated_at}
      >
        {formatDateTime(document.updated_at)}
      </time>

      <div className="col-start-2 flex flex-wrap justify-end gap-0.5 min-[701px]:col-start-auto">
        <button
          aria-label={`预览文档：${document.title}`}
          className={ICON_BUTTON_CLASS}
          disabled={hasNoVersions}
          onClick={() => onPreview(document)}
          title={hasNoVersions ? "暂无可预览版本" : "预览文档"}
          type="button"
        >
          <Eye
            aria-hidden="true"
            focusable="false"
            size={15}
            strokeWidth={1.7}
          />
        </button>
        {canManage ? (
          <>
            <button
              aria-label={`重命名文档：${document.title}`}
              className={ICON_BUTTON_CLASS}
              onClick={() => onRename(document)}
              title="重命名文档"
              type="button"
            >
              <Pencil
                aria-hidden="true"
                focusable="false"
                size={15}
                strokeWidth={1.7}
              />
            </button>
            <button
              aria-label={`添加新版本：${document.title}`}
              className={ICON_BUTTON_CLASS}
              disabled={document.pending_version_id !== null}
              onClick={() => onReplace(document)}
              title={
                document.pending_version_id
                  ? "已有版本正在处理中"
                  : "添加新版本"
              }
              type="button"
            >
              <Upload
                aria-hidden="true"
                focusable="false"
                size={15}
                strokeWidth={1.7}
              />
            </button>
          </>
        ) : null}
        <button
          aria-label={`版本历史：${document.title}`}
          className={ICON_BUTTON_CLASS}
          onClick={() => onVersions(document)}
          title="版本历史"
          type="button"
        >
          <History
            aria-hidden="true"
            focusable="false"
            size={15}
            strokeWidth={1.7}
          />
        </button>
        {canManage ? (
          <button
            aria-label={`删除文档：${document.title}`}
            className={cn(ICON_BUTTON_CLASS, ICON_BUTTON_DANGER_CLASS)}
            onClick={() => onDelete(document)}
            title="删除文档"
            type="button"
          >
            <Trash2
              aria-hidden="true"
              focusable="false"
              size={15}
              strokeWidth={1.7}
            />
          </button>
        ) : null}
      </div>
    </article>
  );
}

export function KnowledgeDetailPage() {
  const { user } = useAuth();
  const { baseId } = useParams<{ baseId: string }>();
  const [searchParams, setSearchParams] = useSearchParams();
  const page = parsePage(searchParams.get("page"));
  const statusFilter = parseStatusFilter(searchParams);
  const queryParam = searchParams.get("q") ?? "";
  const [searchDraft, setSearchDraft] = useState(queryParam);

  useEffect(() => {
    setSearchDraft(queryParam);
  }, [queryParam]);

  useEffect(() => {
    const trimmedDraft = searchDraft.trim();
    const trimmedParam = queryParam.trim();
    if (trimmedDraft === trimmedParam) {
      return;
    }
    const timer = window.setTimeout(() => {
      setSearchParams(
        buildDetailSearchParams(trimmedDraft, statusFilter, 1),
        { replace: true },
      );
    }, 300);
    return () => window.clearTimeout(timer);
  }, [queryParam, searchDraft, setSearchParams, statusFilter]);

  const base = useKnowledgeBase(baseId);
  const documents = useKnowledgeDocuments(
    baseId ?? "",
    {
      page,
      pageSize: PAGE_SIZE,
      ...(queryParam.trim() ? { q: queryParam.trim() } : {}),
      ...(statusFilter !== "all" ? { status: statusFilter } : {}),
    },
    Boolean(baseId) && base.isSuccess,
  );
  const [editBaseOpen, setEditBaseOpen] = useState(false);
  const [deleteBaseOpen, setDeleteBaseOpen] = useState(false);
  const [searchOpen, setSearchOpen] = useState(false);
  const [importOpen, setImportOpen] = useState(false);
  const [renameDocument, setRenameDocument] =
    useState<KnowledgeDocument | null>(null);
  const [replaceDocument, setReplaceDocument] =
    useState<KnowledgeDocument | null>(null);
  const [versionsDocument, setVersionsDocument] =
    useState<KnowledgeDocument | null>(null);
  const [deleteDocument, setDeleteDocument] =
    useState<KnowledgeDocument | null>(null);
  const [previewTarget, setPreviewTarget] = useState<{
    document: KnowledgeDocument;
    version: KnowledgeVersion | null;
  } | null>(null);

  const responsePageSize = documents.data?.page_size ?? PAGE_SIZE;
  const totalCount = documents.data?.total ?? 0;
  const totalPages = totalPageCount(totalCount, responsePageSize);

  useEffect(() => {
    if (base.isSuccess && documents.data && page > totalPages) {
      setSearchParams(
        buildDetailSearchParams(queryParam, statusFilter, totalPages),
        { replace: true },
      );
    }
  }, [
    base.isSuccess,
    documents.data,
    page,
    queryParam,
    setSearchParams,
    statusFilter,
    totalPages,
  ]);

  const goToPage = (nextPage: number) => {
    setSearchParams(buildDetailSearchParams(queryParam, statusFilter, nextPage), {
      replace: true,
    });
  };

  const handleStatusChange = (nextValue: string) => {
    const nextStatus: KnowledgeDocumentStatusFilter =
      nextValue === "ready" ||
      nextValue === "in_progress" ||
      nextValue === "failed"
        ? nextValue
        : "all";
    setSearchParams(buildDetailSearchParams(searchDraft, nextStatus, 1), {
      replace: true,
    });
  };

  const handleSearchSubmit = () => {
    setSearchParams(buildDetailSearchParams(searchDraft, statusFilter, 1), {
      replace: true,
    });
  };

  const handleResetFilters = () => {
    setSearchDraft("");
    setSearchParams({}, { replace: true });
  };

  const handleImported = () => {
    if (page !== 1 || statusFilter !== "all" || queryParam.trim()) {
      setSearchDraft("");
      setSearchParams({}, { replace: true });
    }
  };

  const handleDocumentDeleted = () => {
    if (page > 1 && documents.data?.items.length === 1) {
      goToPage(page - 1);
    }
    setDeleteDocument(null);
  };

  if (!baseId) {
    return <NavigateToKnowledge />;
  }

  if (base.isPending) {
    return (
      <div className={PAGE_SHELL_CLASS}>
        <div className={PAGE_LOADING_CLASS} role="status">
          正在加载知识库…
        </div>
      </div>
    );
  }

  if (base.isError) {
    const notFound = isKnowledgeNotFound(base.error);
    return (
      <div className={cn(PAGE_SHELL_CLASS, "flex flex-col gap-3.5")}>
        <EmptyState
          action={
            <Button asChild variant="primary">
              <Link to="/knowledge">返回知识库</Link>
            </Button>
          }
          description={
            notFound
              ? "该知识库不存在、已删除，或你当前无权访问。"
              : "知识库信息暂时无法加载，请稍后重试。"
          }
          icon="book"
          title={notFound ? "知识库不存在或不可访问" : "知识库加载失败"}
        />
        {!notFound ? (
          <InlineAlert
            action={
              <button
                className={TEXT_BUTTON_CLASS}
                onClick={() => void base.refetch()}
                type="button"
              >
                重试
              </button>
            }
            size="compact"
            variant="danger"
          >
            {knowledgeErrorMessage(base.error)}
          </InlineAlert>
        ) : null}
      </div>
    );
  }

  const scope = base.data.visibility_scope;
  const departmentName = resolveUserDepartmentName(
    user,
    base.data.owner_department_id,
  );
  const extraGrantCount = countExtraVisibilityGrants(base.data);
  const canManage = canManageKnowledgeBase(user, base.data);
  const hasFilters = statusFilter !== "all" || Boolean(queryParam.trim());

  return (
    <div className={cn(PAGE_SHELL_CLASS, "lg:pt-6")}>
      <nav
        aria-label="面包屑"
        className="mb-3 flex items-center gap-1.5 text-xs text-text-tertiary"
      >
        <Link
          className="transition-colors hover:text-text-primary"
          to="/knowledge"
        >
          知识库
        </Link>
        <ChevronRight aria-hidden="true" className="h-3.5 w-3.5" />
        <span className="truncate text-text-secondary">{base.data.name}</span>
      </nav>

      <header className="mb-6 rounded-[14px] border border-border-default bg-canvas p-[18px] shadow-xs sm:p-5 lg:px-[26px] lg:py-6">
        <div className="flex flex-col items-start justify-between gap-4 lg:flex-row lg:gap-6">
          <div className="min-w-0">
            <div className="mb-1.5 flex flex-wrap items-center gap-2">
              <VisibilityBadge
                departmentName={departmentName}
                scope={scope}
              />
              {extraGrantCount > 0 ? (
                <Badge variant="info">额外共享 {extraGrantCount} 项</Badge>
              ) : null}
              {!canManage ? <Badge variant="neutral">只读</Badge> : null}
            </div>
            <h1 className="text-[clamp(24px,2.8vw,32px)] leading-[1.2] font-semibold tracking-[-0.025em] text-text-primary [overflow-wrap:anywhere]">
              {base.data.name}
            </h1>
            <p className="mt-2 max-w-[690px] text-sm leading-[1.65] text-text-secondary">
              {base.data.description || "未填写知识库说明"}
            </p>
            <p className="mt-2.5 font-mono text-xs leading-[1.6] text-text-tertiary tabular-nums">
              {base.data.document_count} 份文档 · 创建于{" "}
              {formatDateTime(base.data.created_at)} · 更新于{" "}
              {formatDateTime(base.data.updated_at)}
            </p>
          </div>
          <div className="flex w-full shrink-0 flex-wrap justify-start gap-2 max-[700px]:[&>*]:flex-[1_1_145px] lg:w-auto lg:justify-end">
            <Button
              onClick={() => setSearchOpen(true)}
              type="button"
              variant="outline"
            >
              <Search
                aria-hidden="true"
                focusable="false"
                size={14}
                strokeWidth={1.7}
              />
              检索测试
            </Button>
            {canManage ? (
              <>
                <Button
                  onClick={() => setImportOpen(true)}
                  type="button"
                  variant="primary"
                >
                  <Plus
                    aria-hidden="true"
                    focusable="false"
                    size={14}
                    strokeWidth={1.7}
                  />
                  添加资料
                </Button>
                <DropdownMenu>
                  <DropdownMenuTrigger asChild>
                    <Button
                      aria-label="更多知识库操作"
                      className="max-[700px]:flex-none"
                      size="icon"
                      type="button"
                      variant="outline"
                    >
                      <MoreHorizontal
                        aria-hidden="true"
                        focusable="false"
                        size={16}
                        strokeWidth={1.7}
                      />
                    </Button>
                  </DropdownMenuTrigger>
                  <DropdownMenuContent align="end">
                    <DropdownMenuItem onSelect={() => setEditBaseOpen(true)}>
                      <Pencil
                        aria-hidden="true"
                        className="h-4 w-4 text-text-tertiary"
                        strokeWidth={1.7}
                      />
                      编辑知识库
                    </DropdownMenuItem>
                    <DropdownMenuSeparator />
                    <DropdownMenuItem
                      destructive
                      onSelect={() => setDeleteBaseOpen(true)}
                    >
                      <Trash2
                        aria-hidden="true"
                        className="h-4 w-4"
                        strokeWidth={1.7}
                      />
                      删除知识库
                    </DropdownMenuItem>
                  </DropdownMenuContent>
                </DropdownMenu>
              </>
            ) : null}
          </div>
        </div>
      </header>

      <div className="mb-3 flex flex-col gap-3 px-0.5 py-1">
        <div>
          <h2 className="text-xl font-semibold tracking-[-0.02em] text-text-primary">
            文档
          </h2>
          <p className="mt-1 max-w-[620px] text-[13px] leading-[1.6] text-text-secondary">
            点击文档标题或预览图标可查看原件与检索分片；排队和处理中会自动刷新。
          </p>
        </div>

        <div className="flex flex-wrap items-center justify-between gap-3">
          <Tabs
            onValueChange={handleStatusChange}
            value={statusFilter}
            variant="segmented"
          >
            <TabsList aria-label="按处理状态筛选文档">
              {STATUS_FILTER_OPTIONS.map((option) => (
                <TabsTrigger key={option.value} value={option.value}>
                  {option.label}
                </TabsTrigger>
              ))}
            </TabsList>
          </Tabs>

          <form
            className="relative w-full min-[701px]:w-[280px]"
            onSubmit={(event) => {
              event.preventDefault();
              handleSearchSubmit();
            }}
          >
            <Search
              aria-hidden="true"
              className="pointer-events-none absolute top-1/2 left-3 h-4 w-4 -translate-y-1/2 text-text-tertiary"
              strokeWidth={1.7}
            />
            <Input
              aria-label="搜索文档"
              className="pr-8 pl-9"
              onChange={(event) => setSearchDraft(event.target.value)}
              placeholder="搜索文档标题"
              type="search"
              value={searchDraft}
            />
            {searchDraft ? (
              <button
                aria-label="清空文档搜索"
                className="absolute top-1/2 right-2 inline-flex h-6 w-6 -translate-y-1/2 items-center justify-center rounded-md text-text-tertiary transition-colors hover:bg-subtle hover:text-text-primary"
                onClick={() => {
                  setSearchDraft("");
                  setSearchParams(
                    buildDetailSearchParams("", statusFilter, 1),
                    { replace: true },
                  );
                }}
                type="button"
              >
                <X aria-hidden="true" className="h-3.5 w-3.5" />
              </button>
            ) : null}
          </form>
        </div>
      </div>

      {documents.isPending ? (
        <div className={PAGE_LOADING_CLASS} role="status">
          正在加载文档…
        </div>
      ) : documents.isError ? (
        <InlineAlert
          action={
            <button
              className={TEXT_BUTTON_CLASS}
              onClick={() => void documents.refetch()}
              type="button"
            >
              重试
            </button>
          }
          size="compact"
          variant="danger"
        >
          {knowledgeErrorMessage(documents.error)}
        </InlineAlert>
      ) : documents.data.items.length === 0 && page === 1 ? (
        <EmptyState
          action={
            hasFilters ? (
              <Button
                onClick={handleResetFilters}
                type="button"
                variant="outline"
              >
                清空筛选
              </Button>
            ) : canManage ? (
              <Button
                onClick={() => setImportOpen(true)}
                type="button"
                variant="primary"
              >
                <Plus
                  aria-hidden="true"
                  focusable="false"
                  size={14}
                  strokeWidth={1.7}
                />
                添加资料
              </Button>
            ) : undefined
          }
          description={
            hasFilters
              ? queryParam.trim()
                ? `没有匹配「${queryParam.trim()}」的文档，可调整关键词或清空筛选。`
                : "当前状态筛选下没有文档。"
              : canManage
                ? "上传文件或粘贴文本后，后端会在后台完成解析、OCR 和索引。"
                : "当前知识库尚未导入文档，你可以稍后再来查看或检索。"
          }
          icon={hasFilters ? "search" : "upload"}
          title={hasFilters ? "未找到匹配的文档" : "还没有文档"}
        />
      ) : (
        <section
          aria-label="知识库文档列表"
          className={cn(SURFACE_CARD_CLASS, "overflow-hidden")}
        >
          <div
            aria-hidden="true"
            className={cn(
              "hidden min-h-[39px] items-center border-b border-border-subtle bg-subtle px-[18px] font-mono text-xs tracking-[0.06em] text-text-tertiary uppercase min-[701px]:grid [&>:last-child]:text-right",
              DOC_GRID_COLS_CLASS,
            )}
          >
            <span>文档</span>
            <span>状态</span>
            <span>更新时间</span>
            <span>操作</span>
          </div>
          {documents.data.items.map((document) => (
            <DocumentRow
              baseId={baseId}
              canManage={canManage}
              document={document}
              key={document.id}
              onDelete={setDeleteDocument}
              onPreview={(doc) =>
                setPreviewTarget({
                  document: doc,
                  version: doc.latest_version,
                })
              }
              onRename={setRenameDocument}
              onReplace={setReplaceDocument}
              onVersions={setVersionsDocument}
            />
          ))}
          <KnowledgePagination
            ariaLabel="文档分页"
            itemUnit="份文档"
            onPageChange={goToPage}
            page={page}
            pageSize={responsePageSize}
            total={totalCount}
          />
        </section>
      )}

      <KnowledgeSearchDialog
        baseId={baseId}
        onClose={() => setSearchOpen(false)}
        open={searchOpen}
      />

      <KnowledgeDocumentPreviewSheet
        baseId={baseId}
        document={previewTarget?.document ?? null}
        onOpenChange={(nextOpen) => {
          if (!nextOpen) {
            setPreviewTarget(null);
          }
        }}
        open={Boolean(previewTarget)}
        version={previewTarget?.version ?? null}
      />

      {canManage ? (
        <>
          <KnowledgeIngestDialog
            baseId={baseId}
            onClose={() => setImportOpen(false)}
            onImported={handleImported}
            open={importOpen}
          />
          {editBaseOpen ? (
            <EditKnowledgeBaseDialog
              base={base.data}
              onClose={() => setEditBaseOpen(false)}
              open
            />
          ) : null}
          {deleteBaseOpen ? (
            <DeleteKnowledgeBaseDialog
              base={base.data}
              onClose={() => setDeleteBaseOpen(false)}
              open
            />
          ) : null}
          {renameDocument ? (
            <RenameKnowledgeDocumentDialog
              baseId={baseId}
              document={renameDocument}
              onClose={() => setRenameDocument(null)}
              open
            />
          ) : null}
          {replaceDocument ? (
            <KnowledgeIngestDialog
              baseId={baseId}
              document={replaceDocument}
              onClose={() => setReplaceDocument(null)}
              onImported={handleImported}
              open
            />
          ) : null}
          {deleteDocument ? (
            <DeleteKnowledgeDocumentDialog
              baseId={baseId}
              document={deleteDocument}
              onClose={() => setDeleteDocument(null)}
              onDeleted={handleDocumentDeleted}
              open
            />
          ) : null}
        </>
      ) : null}

      {versionsDocument ? (
        <VersionHistoryDialog
          baseId={baseId}
          canManage={canManage}
          document={versionsDocument}
          onClose={() => setVersionsDocument(null)}
          onPreviewVersion={(version) => {
            const targetDoc = versionsDocument;
            setVersionsDocument(null);
            setPreviewTarget({ document: targetDoc, version });
          }}
          open
        />
      ) : null}
    </div>
  );
}

function NavigateToKnowledge() {
  return (
    <div className={PAGE_SHELL_CLASS}>
      <EmptyState
        action={
          <Button asChild variant="primary">
            <Link to="/knowledge">返回知识库</Link>
          </Button>
        }
        description="缺少知识库标识，无法打开详情页。"
        icon="book"
        title="知识库地址无效"
      />
    </div>
  );
}
