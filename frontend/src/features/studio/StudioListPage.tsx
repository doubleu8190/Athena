import { useQueryClient } from "@tanstack/react-query";
import { ChevronDown, ChevronRight, Eye, Plus, Workflow } from "lucide-react";
import { useId, useState } from "react";
import { Link, useNavigate } from "react-router-dom";

import { Badge } from "../../shared/ui/Badge";
import { Button } from "../../shared/ui/Button";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "../../shared/ui/Select";
import { createStudioGraph } from "./api";
import { GraphCanvas } from "./editor/GraphCanvas";
import { studioQueryKeys, useStudioCatalog, useStudioGraphs } from "./hooks";
import { TemplatePreviewModal } from "./TemplatePreviewModal";
import { suggestTemplateGraphMeta, summarizeTemplate } from "./templates";
import type { StudioGraphTemplate } from "./types";

const ALL_KINDS_VALUE = "__all__";
const BLANK_TEMPLATE_VALUE = "__blank__";

export function StudioListPage() {
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const templateSelectId = useId();
  const [kindFilter, setKindFilter] = useState<string>("");
  const [keyword, setKeyword] = useState("");
  const [showTemplates, setShowTemplates] = useState(true);
  const [previewTemplate, setPreviewTemplate] =
    useState<StudioGraphTemplate | null>(null);
  const [showCreate, setShowCreate] = useState(false);
  const [newSlug, setNewSlug] = useState("");
  const [lastSuggestedSlug, setLastSuggestedSlug] = useState("");
  const [newName, setNewName] = useState("");
  const [newDesc, setNewDesc] = useState("");
  const [selectedTemplateId, setSelectedTemplateId] = useState<string>("");
  const [createError, setCreateError] = useState<string | null>(null);
  const [creating, setCreating] = useState(false);

  const { data, isLoading } = useStudioGraphs(kindFilter || undefined, keyword || undefined);
  const { data: catalog } = useStudioCatalog();
  const templates = catalog?.templates ?? [];
  const existingSlugs = (data?.items ?? []).map((item) => item.slug);
  const selectedTemplate = templates.find((item) => item.id === selectedTemplateId);

  function openCreateWithTemplate(template: StudioGraphTemplate | null) {
    setCreateError(null);
    if (template) {
      const suggestion = suggestTemplateGraphMeta(template, existingSlugs);
      setSelectedTemplateId(template.id);
      setNewSlug(suggestion.slug);
      setLastSuggestedSlug(suggestion.slug);
      setNewName(suggestion.name);
      setNewDesc(suggestion.description);
    } else {
      setSelectedTemplateId("");
      setNewSlug("");
      setLastSuggestedSlug("");
      setNewName("");
      setNewDesc("");
    }
    setShowCreate(true);
  }

  function handleSelectTemplate(templateId: string) {
    setSelectedTemplateId(templateId);
    const matched = templates.find((item) => item.id === templateId);
    if (matched) {
      const suggestion = suggestTemplateGraphMeta(matched, existingSlugs);
      if (!newSlug.trim() || newSlug === lastSuggestedSlug) {
        setNewSlug(suggestion.slug);
        setLastSuggestedSlug(suggestion.slug);
      }
      if (!newName.trim()) {
        setNewName(suggestion.name);
      }
      if (!newDesc.trim()) {
        setNewDesc(suggestion.description);
      }
    }
  }

  async function handleCreate() {
    if (!newSlug.trim() || !newName.trim()) {
      setCreateError("请填写 slug 与名称");
      return;
    }
    try {
      setCreating(true);
      setCreateError(null);
      const created = await createStudioGraph({
        slug: newSlug.trim(),
        name: newName.trim(),
        description: newDesc.trim(),
        spec: selectedTemplate
          ? {
              ...selectedTemplate.spec,
              slug: newSlug.trim(),
              name: newName.trim(),
            }
          : undefined,
      });
      await queryClient.invalidateQueries({ queryKey: ["studio", "graphs"] });
      setShowCreate(false);
      setSelectedTemplateId("");
      navigate(`/admin/studio/${created.id}`);
    } catch (err) {
      setCreateError(err instanceof Error ? err.message : "创建图定义失败");
    } finally {
      setCreating(false);
    }
  }

  return (
    <div className="mx-auto flex w-full max-w-6xl flex-col gap-5 px-6 py-6">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h1 className="flex items-center gap-2 text-lg font-semibold text-text-primary">
            <Workflow className="h-5 w-5 text-brand" />
            Graph Studio
          </h1>
          <p className="mt-1 text-xs text-text-secondary">
            统一管理声明式工作流与内置代码图快照，支持实时 trace 观测与时间旅行调试
          </p>
        </div>
        <Button onClick={() => openCreateWithTemplate(null)} size="sm">
          <Plus className="mr-1.5 h-4 w-4" />
          新建工作流
        </Button>
      </div>

      {templates.length > 0 && (
        <section className="rounded-xl border border-border-subtle bg-canvas">
          <button
            className="flex w-full items-center justify-between px-4 py-3 text-left text-xs font-semibold text-text-primary hover:bg-surface-subtle/30"
            onClick={() => setShowTemplates((prev) => !prev)}
            type="button"
          >
            <span className="flex items-center gap-1.5">
              {showTemplates ? (
                <ChevronDown className="h-4 w-4 text-text-secondary" />
              ) : (
                <ChevronRight className="h-4 w-4 text-text-secondary" />
              )}
              内置工作流模板
              <Badge variant="neutral">{templates.length}</Badge>
            </span>
            <span className="text-[11px] font-normal text-text-secondary">
              {showTemplates ? "收起" : "展开"}
            </span>
          </button>

          {showTemplates && (
            <div className="grid grid-cols-1 gap-3 border-t border-border-subtle p-4 sm:grid-cols-2 lg:grid-cols-4">
              {templates.map((tpl) => {
                const summary = summarizeTemplate(tpl);
                return (
                  <div
                    className="flex flex-col justify-between gap-3 rounded-xl border border-border-subtle bg-surface-subtle/20 p-3.5"
                    key={tpl.id}
                  >
                    <div className="flex flex-col gap-2">
                      <div className="flex items-start justify-between gap-2">
                        <div className="text-xs font-semibold text-text-primary">
                          {tpl.name}
                        </div>
                        <Badge variant="neutral">{summary.nodeCount} 节点</Badge>
                      </div>
                      <p className="line-clamp-2 text-[11px] leading-relaxed text-text-secondary">
                        {tpl.description}
                      </p>
                      <div className="flex flex-wrap gap-1">
                        {summary.patternTags.map((tag) => (
                          <Badge key={tag} variant="brand">
                            {tag}
                          </Badge>
                        ))}
                      </div>
                    </div>
                    <div className="flex items-center gap-2 pt-1">
                      <Button
                        className="flex-1"
                        onClick={() => setPreviewTemplate(tpl)}
                        size="sm"
                        variant="secondary"
                      >
                        <Eye className="mr-1 h-3.5 w-3.5" />
                        预览拓扑
                      </Button>
                      <Button
                        className="flex-1"
                        onClick={() => openCreateWithTemplate(tpl)}
                        size="sm"
                      >
                        使用模板
                      </Button>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </section>
      )}

      <div className="flex flex-wrap items-center gap-2">
        <input
          className="w-64 rounded-lg border border-border-subtle bg-canvas px-3 py-1.5 text-xs"
          onChange={(e) => setKeyword(e.target.value)}
          placeholder="搜索 slug 或名称…"
          value={keyword}
        />
        <Select
          onValueChange={(value) =>
            setKindFilter(value === ALL_KINDS_VALUE ? "" : value)
          }
          value={kindFilter || ALL_KINDS_VALUE}
        >
          <SelectTrigger aria-label="按类型筛选" className="w-36">
            <SelectValue />
          </SelectTrigger>
          <SelectContent>
            <SelectItem value={ALL_KINDS_VALUE}>全部类型</SelectItem>
            <SelectItem value="DECLARATIVE">DECLARATIVE</SelectItem>
            <SelectItem value="CODE">CODE</SelectItem>
          </SelectContent>
        </Select>
      </div>

      <div className="overflow-hidden rounded-xl border border-border-subtle bg-canvas">
        <table className="w-full text-left text-xs">
          <thead className="border-b border-border-subtle bg-surface-subtle/40 text-text-secondary">
            <tr>
              <th className="px-4 py-2.5 font-medium">名称</th>
              <th className="px-4 py-2.5 font-medium">Slug</th>
              <th className="px-4 py-2.5 font-medium">类型</th>
              <th className="px-4 py-2.5 font-medium">状态</th>
              <th className="px-4 py-2.5 font-medium text-right">操作</th>
            </tr>
          </thead>
          <tbody className="divide-y divide-border-subtle">
            {isLoading && (
              <tr>
                <td className="px-4 py-6 text-center text-text-secondary" colSpan={5}>
                  加载中…
                </td>
              </tr>
            )}
            {!isLoading && (data?.items?.length ?? 0) === 0 && (
              <tr>
                <td className="px-4 py-6 text-center text-text-secondary" colSpan={5}>
                  暂无图定义
                </td>
              </tr>
            )}
            {(data?.items ?? []).map((item) => (
              <tr className="hover:bg-surface-subtle/30" key={item.id}>
                <td className="px-4 py-3 font-medium text-text-primary">
                  {item.name}
                </td>
                <td className="px-4 py-3 font-mono text-[11px] text-text-secondary">
                  {item.slug}
                </td>
                <td className="px-4 py-3">
                  <Badge variant={item.kind === "CODE" ? "info" : "brand"}>
                    {item.kind}
                  </Badge>
                </td>
                <td className="px-4 py-3">
                  {item.active_version_id ? (
                    <Badge variant="success">已发布</Badge>
                  ) : (
                    <Badge variant="neutral">仅草稿</Badge>
                  )}
                  {item.has_draft && item.active_version_id && (
                    <Badge className="ml-1.5" variant="warning">
                      有未发布草稿
                    </Badge>
                  )}
                </td>
                <td className="px-4 py-3 text-right">
                  <Link
                    className="text-brand hover:underline"
                    to={`/admin/studio/${item.id}`}
                  >
                    打开工作台
                  </Link>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      {previewTemplate && (
        <TemplatePreviewModal
          onClose={() => setPreviewTemplate(null)}
          onUseTemplate={(tpl) => {
            setPreviewTemplate(null);
            openCreateWithTemplate(tpl);
          }}
          template={previewTemplate}
        />
      )}

      {showCreate && (
        <div
          aria-modal="true"
          className="fixed inset-0 z-50 flex items-center justify-center bg-black/40 p-4"
          role="dialog"
        >
          <div className="w-full max-w-3xl rounded-2xl border border-border-subtle bg-canvas p-5 shadow-lg">
            <div className="text-sm font-semibold text-text-primary">
              新建声明式工作流
            </div>
            <div className="mt-4 grid grid-cols-1 gap-5 md:grid-cols-[300px_1fr]">
              <div className="flex flex-col gap-3 text-xs">
                <div className="flex flex-col gap-1">
                  <label
                    className="text-text-secondary"
                    htmlFor={templateSelectId}
                  >
                    模板
                  </label>
                  <Select
                    onValueChange={(value) =>
                      handleSelectTemplate(
                        value === BLANK_TEMPLATE_VALUE ? "" : value,
                      )
                    }
                    value={selectedTemplateId || BLANK_TEMPLATE_VALUE}
                  >
                    <SelectTrigger id={templateSelectId}>
                      <SelectValue />
                    </SelectTrigger>
                    <SelectContent>
                      <SelectItem value={BLANK_TEMPLATE_VALUE}>
                        空白工作流
                      </SelectItem>
                      {templates.map((tpl) => (
                        <SelectItem key={tpl.id} value={tpl.id}>
                          {tpl.name}
                        </SelectItem>
                      ))}
                    </SelectContent>
                  </Select>
                </div>
                <label className="flex flex-col gap-1">
                  <span className="text-text-secondary">Slug</span>
                  <input
                    className="rounded-lg border border-border-subtle bg-canvas px-2.5 py-1.5 font-mono"
                    onChange={(e) => setNewSlug(e.target.value)}
                    placeholder="payroll_variance_review"
                    value={newSlug}
                  />
                </label>
                <label className="flex flex-col gap-1">
                  <span className="text-text-secondary">名称</span>
                  <input
                    className="rounded-lg border border-border-subtle bg-canvas px-2.5 py-1.5"
                    onChange={(e) => setNewName(e.target.value)}
                    placeholder="薪酬差异稽核工作流"
                    value={newName}
                  />
                </label>
                <label className="flex flex-col gap-1">
                  <span className="text-text-secondary">描述</span>
                  <input
                    className="rounded-lg border border-border-subtle bg-canvas px-2.5 py-1.5"
                    onChange={(e) => setNewDesc(e.target.value)}
                    value={newDesc}
                  />
                </label>
                {createError && (
                  <div className="text-red-600">{createError}</div>
                )}
              </div>

              <div className="flex min-h-[260px] flex-col gap-2">
                <div className="text-[11px] font-medium text-text-secondary">
                  拓扑预览
                </div>
                {selectedTemplate ? (
                  <div className="min-h-[260px] flex-1">
                    <GraphCanvas compact readOnly spec={selectedTemplate.spec} />
                  </div>
                ) : (
                  <div className="flex min-h-[260px] flex-1 items-center justify-center rounded-xl border border-dashed border-border-subtle bg-surface-subtle/20 text-xs text-text-secondary">
                    空白工作流默认包含单个起始节点
                  </div>
                )}
              </div>
            </div>
            <div className="mt-5 flex justify-end gap-2">
              <Button
                onClick={() => setShowCreate(false)}
                size="sm"
                variant="secondary"
              >
                取消
              </Button>
              <Button
                disabled={creating}
                onClick={() => void handleCreate()}
                size="sm"
              >
                {creating ? "创建中…" : "创建"}
              </Button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
export { studioQueryKeys };
