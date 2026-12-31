import {
  ArrowRight,
  BookText,
  Pencil,
  Plus,
  Search,
  Trash2,
  X,
} from "lucide-react";
import { useEffect, useState } from "react";
import { Link, useSearchParams } from "react-router-dom";

import { formatDateTime } from "../../shared/lib/format";
import { parsePage } from "../../shared/lib/pagination";
import {
  Badge,
  Button,
  InlineAlert,
  Input,
  PAGE_DESC_CLASS,
  PAGE_HEADING_CLASS,
  PAGE_HEADING_COPY_CLASS,
  PAGE_LOADING_CLASS,
  PAGE_SHELL_CLASS,
  PAGE_TITLE_CLASS,
  TEXT_BUTTON_CLASS,
  Tabs,
  TabsList,
  TabsTrigger,
  VisibilityBadge,
  type VisibilityScope,
} from "../../shared/ui";
import { EmptyState } from "../../shared/ui/EmptyState";
import { useAuth } from "../auth/AuthProvider";
import { isSuperAdmin, resolveUserDepartmentName } from "../auth/model";
import {
  DeleteKnowledgeBaseDialog,
  EditKnowledgeBaseDialog,
  NewKnowledgeBaseDialog,
} from "./KnowledgeBaseDialogs";
import {
  KnowledgePagination,
  totalPageCount,
} from "./KnowledgePagination";
import { knowledgeErrorMessage } from "./errorMessages";
import { useKnowledgeList } from "./hooks";
import {
  canManageKnowledgeBase,
  countExtraVisibilityGrants,
  type KnowledgeBase,
} from "./model";

const PAGE_SIZE = 12;

type ScopeFilterValue = "all" | VisibilityScope;

const SCOPE_FILTER_OPTIONS: ReadonlyArray<{
  label: string;
  value: ScopeFilterValue;
}> = [
  { label: "全部", value: "all" },
  { label: "全公司", value: "company" },
  { label: "部门共享", value: "department" },
  { label: "指定范围", value: "restricted" },
  { label: "个人", value: "personal" },
];

/** 解析知识库目录页的可见性筛选参数 ?scope=。 */
function parseScopeFilter(searchParams: URLSearchParams): ScopeFilterValue {
  const raw = searchParams.get("scope");
  if (
    raw === "company" ||
    raw === "department" ||
    raw === "personal" ||
    raw === "restricted"
  ) {
    return raw;
  }
  return "all";
}

function buildSearchParams(
  scope: ScopeFilterValue,
  query: string,
  nextPage: number,
): Record<string, string> {
  const params: Record<string, string> = {};
  if (scope !== "all") {
    params.scope = scope;
  }
  const trimmed = query.trim();
  if (trimmed) {
    params.q = trimmed;
  }
  if (nextPage > 1) {
    params.page = String(nextPage);
  }
  return params;
}

export function KnowledgePage() {
  const { user } = useAuth();
  const [searchParams, setSearchParams] = useSearchParams();
  const page = parsePage(searchParams.get("page"));
  const scopeFilter = parseScopeFilter(searchParams);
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
      setSearchParams(buildSearchParams(scopeFilter, trimmedDraft, 1), {
        replace: true,
      });
    }, 300);
    return () => window.clearTimeout(timer);
  }, [queryParam, scopeFilter, searchDraft, setSearchParams]);

  const bases = useKnowledgeList({
    page,
    pageSize: PAGE_SIZE,
    ...(isSuperAdmin(user) ? { includeManageable: true } : {}),
    ...(scopeFilter !== "all" ? { visibilityScope: scopeFilter } : {}),
    ...(queryParam.trim() ? { q: queryParam.trim() } : {}),
  });
  const [newBaseOpen, setNewBaseOpen] = useState(false);
  const [editBase, setEditBase] = useState<KnowledgeBase | null>(null);
  const [deleteBase, setDeleteBase] = useState<KnowledgeBase | null>(null);
  const responsePageSize = bases.data?.page_size ?? PAGE_SIZE;
  const totalCount = bases.data?.total ?? 0;
  const totalPages = totalPageCount(totalCount, responsePageSize);

  useEffect(() => {
    if (bases.data && page > totalPages) {
      setSearchParams(buildSearchParams(scopeFilter, queryParam, totalPages), {
        replace: true,
      });
    }
  }, [bases.data, page, queryParam, scopeFilter, setSearchParams, totalPages]);

  const goToPage = (nextPage: number) => {
    setSearchParams(buildSearchParams(scopeFilter, queryParam, nextPage), {
      replace: true,
    });
  };

  const handleScopeChange = (nextValue: string) => {
    const nextScope: ScopeFilterValue =
      nextValue === "company" ||
      nextValue === "department" ||
      nextValue === "restricted" ||
      nextValue === "personal"
        ? nextValue
        : "all";
    setSearchParams(buildSearchParams(nextScope, searchDraft, 1), {
      replace: true,
    });
  };

  const handleSearchSubmit = () => {
    setSearchParams(buildSearchParams(scopeFilter, searchDraft, 1), {
      replace: true,
    });
  };

  const handleResetFilters = () => {
    setSearchDraft("");
    setSearchParams({}, { replace: true });
  };

  const handleDeleted = () => {
    if (page > 1 && bases.data?.items.length === 1) {
      goToPage(page - 1);
    }
    setDeleteBase(null);
  };

  const activeFilterLabel =
    SCOPE_FILTER_OPTIONS.find((item) => item.value === scopeFilter)?.label ??
    "全部";
  const hasFilters = scopeFilter !== "all" || Boolean(queryParam.trim());

  return (
    <div className={PAGE_SHELL_CLASS}>
      <header className={PAGE_HEADING_CLASS}>
        <div className={PAGE_HEADING_COPY_CLASS}>
          <h1 className={PAGE_TITLE_CLASS}>知识库</h1>
          <p className={PAGE_DESC_CLASS}>
            管理全公司、部门共享与个人可检索文档资料。只读知识库可在对话中直接检索，仅对应管理员可编辑维护。
          </p>
        </div>
        <Button
          onClick={() => setNewBaseOpen(true)}
          type="button"
          variant="primary"
        >
          <Plus aria-hidden="true" focusable="false" size={14} strokeWidth={1.7} />
          新建知识库
        </Button>
      </header>

      <div className="mb-3.5 flex flex-wrap items-center justify-between gap-3">
        <Tabs
          onValueChange={handleScopeChange}
          value={scopeFilter}
          variant="segmented"
        >
          <TabsList aria-label="按可见范围筛选知识库">
            {SCOPE_FILTER_OPTIONS.map((option) => (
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
            aria-label="搜索知识库"
            className="pr-8 pl-9"
            onChange={(event) => setSearchDraft(event.target.value)}
            placeholder="搜索知识库名称或说明"
            type="search"
            value={searchDraft}
          />
          {searchDraft ? (
            <button
              aria-label="清空知识库搜索"
              className="absolute top-1/2 right-2 inline-flex h-6 w-6 -translate-y-1/2 items-center justify-center rounded-md text-text-tertiary transition-colors hover:bg-subtle hover:text-text-primary"
              onClick={() => {
                setSearchDraft("");
                setSearchParams(buildSearchParams(scopeFilter, "", 1), {
                  replace: true,
                });
              }}
              type="button"
            >
              <X aria-hidden="true" className="h-3.5 w-3.5" />
            </button>
          ) : null}
        </form>
      </div>

      {bases.isPending ? (
        <div className={PAGE_LOADING_CLASS} role="status">
          正在加载知识库…
        </div>
      ) : bases.isError ? (
        <InlineAlert
          action={
            <button
              className={TEXT_BUTTON_CLASS}
              onClick={() => void bases.refetch()}
              type="button"
            >
              重试
            </button>
          }
          size="compact"
          variant="danger"
        >
          {knowledgeErrorMessage(bases.error)}
        </InlineAlert>
      ) : bases.data.items.length === 0 && page === 1 ? (
        <EmptyState
          action={
            !hasFilters ? (
              <Button
                onClick={() => setNewBaseOpen(true)}
                type="button"
                variant="primary"
              >
                <Plus
                  aria-hidden="true"
                  focusable="false"
                  size={14}
                  strokeWidth={1.7}
                />
                新建知识库
              </Button>
            ) : (
              <Button
                onClick={handleResetFilters}
                type="button"
                variant="outline"
              >
                清空筛选
              </Button>
            )
          }
          description={
            !hasFilters
              ? "创建知识库后，可以上传文件或粘贴文本，再在对话与项目中使用。"
              : queryParam.trim()
                ? `没有匹配「${queryParam.trim()}」的知识库，可调整关键词或清空筛选。`
                : `当前「${activeFilterLabel}」范围内没有可访问的知识库。`
          }
          icon={queryParam.trim() ? "search" : "book"}
          title={
            !hasFilters
              ? "还没有知识库"
              : queryParam.trim()
                ? "未找到匹配的知识库"
                : `暂无${activeFilterLabel}知识库`
          }
        />
      ) : (
        <section aria-labelledby="knowledge-list-title">
          <div className="mb-[13px] flex min-h-[58px] items-center justify-between gap-[18px] border-b border-border-subtle px-0.5 pb-3.5">
            <div className="flex min-w-0 flex-col gap-0.5">
              <strong
                className="text-[13px] font-semibold text-text-primary"
                id="knowledge-list-title"
              >
                {scopeFilter === "all"
                  ? "全部知识库"
                  : `${activeFilterLabel}知识库`}
              </strong>
              <span className="text-xs text-text-tertiary">
                按后端更新时间倒序排列
              </span>
            </div>
            <span className="font-mono text-xs text-text-tertiary tabular-nums">
              共 {totalCount} 个知识库 · 第 {page} / {totalPages} 页
            </span>
          </div>

          <ul className="m-0 grid list-none grid-cols-1 gap-3 p-0 min-[1181px]:grid-cols-2">
            {bases.data.items.map((base) => {
              const scope = base.visibility_scope;
              const departmentName = resolveUserDepartmentName(
                user,
                base.owner_department_id,
              );
              const extraGrantCount = countExtraVisibilityGrants(base);
              const manageable = canManageKnowledgeBase(user, base);
              return (
                <li
                  className="flex min-h-[220px] min-w-0 flex-col rounded-xl border border-border-default bg-canvas p-4 shadow-xs transition-[border-color,box-shadow,transform] duration-150 hover:-translate-y-px hover:border-brand-border hover:shadow-sm min-[421px]:min-h-[240px] min-[421px]:p-[19px]"
                  key={base.id}
                >
                  <div className="min-w-0">
                    <div className="mb-1.5 flex flex-wrap items-center gap-1.5">
                      <VisibilityBadge
                        departmentName={departmentName}
                        scope={scope}
                      />
                      {extraGrantCount > 0 ? (
                        <Badge variant="info">
                          额外共享 {extraGrantCount} 项
                        </Badge>
                      ) : null}
                      {!manageable ? (
                        <Badge variant="neutral">只读</Badge>
                      ) : null}
                      <span className="ml-auto inline-flex items-center gap-1 font-mono text-xs text-text-tertiary tabular-nums">
                        <BookText
                          aria-hidden="true"
                          className="h-3.5 w-3.5"
                          strokeWidth={1.7}
                        />
                        {base.document_count} 份文档
                      </span>
                    </div>
                    <Link
                      className="flex items-center justify-between gap-4 text-text-primary transition-colors hover:text-brand [&>svg]:shrink-0 [&>svg]:text-brand-hover"
                      to={`/knowledge/${encodeURIComponent(base.id)}`}
                    >
                      <strong className="min-w-0 truncate text-lg font-semibold tracking-[-0.02em]">
                        {base.name}
                      </strong>
                      <ArrowRight
                        aria-hidden="true"
                        focusable="false"
                        size={16}
                        strokeWidth={1.7}
                      />
                    </Link>
                    <p className="mt-2 line-clamp-3 text-sm leading-[1.65] text-text-secondary">
                      {base.description || "未填写说明"}
                    </p>
                  </div>
                  <dl className="mt-auto grid grid-cols-1 gap-2.5 pt-[18px] min-[421px]:grid-cols-2 [&>div]:min-w-0 [&_dt]:font-mono [&_dt]:text-xs [&_dt]:tracking-[0.06em] [&_dt]:text-text-tertiary [&_dt]:uppercase [&_dd]:mt-[3px] [&_dd]:font-mono [&_dd]:text-xs [&_dd]:text-text-secondary">
                    <div>
                      <dt>创建</dt>
                      <dd>{formatDateTime(base.created_at)}</dd>
                    </div>
                    <div>
                      <dt>更新</dt>
                      <dd>{formatDateTime(base.updated_at)}</dd>
                    </div>
                  </dl>
                  {manageable ? (
                    <div className="mt-[15px] flex flex-wrap gap-[7px] border-t border-border-subtle pt-3.5 [&>*]:flex-[1_1_120px] min-[701px]:[&>*]:flex-1">
                      <Button
                        aria-label={`编辑知识库：${base.name}`}
                        onClick={() => setEditBase(base)}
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
                        编辑
                      </Button>
                      <Button
                        aria-label={`删除知识库：${base.name}`}
                        onClick={() => setDeleteBase(base)}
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
                    </div>
                  ) : null}
                </li>
              );
            })}
          </ul>

          <KnowledgePagination
            ariaLabel="知识库分页"
            className="mt-3 rounded-[10px] border border-border-default"
            itemUnit="个知识库"
            onPageChange={goToPage}
            page={page}
            pageSize={responsePageSize}
            total={totalCount}
          />
        </section>
      )}

      <NewKnowledgeBaseDialog
        onClose={() => setNewBaseOpen(false)}
        open={newBaseOpen}
      />
      {editBase ? (
        <EditKnowledgeBaseDialog
          base={editBase}
          onClose={() => setEditBase(null)}
          open
        />
      ) : null}
      {deleteBase ? (
        <DeleteKnowledgeBaseDialog
          base={deleteBase}
          onClose={() => setDeleteBase(null)}
          onDeleted={handleDeleted}
          open
        />
      ) : null}
    </div>
  );
}
