import { useQueryClient } from "@tanstack/react-query";
import { Plus, Workflow } from "lucide-react";
import { useState } from "react";
import { Link, useNavigate } from "react-router-dom";

import { Badge } from "../../shared/ui/Badge";
import { Button } from "../../shared/ui/Button";
import { createStudioGraph } from "./api";
import { studioQueryKeys, useStudioCatalog, useStudioGraphs } from "./hooks";

export function StudioListPage() {
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [kindFilter, setKindFilter] = useState<string>("");
  const [keyword, setKeyword] = useState("");
  const [showCreate, setShowCreate] = useState(false);
  const [newSlug, setNewSlug] = useState("");
  const [newName, setNewName] = useState("");
  const [newDesc, setNewDesc] = useState("");
  const [selectedTemplateId, setSelectedTemplateId] = useState<string>("");
  const [createError, setCreateError] = useState<string | null>(null);
  const [creating, setCreating] = useState(false);

  const { data, isLoading } = useStudioGraphs(kindFilter || undefined, keyword || undefined);
  const { data: catalog } = useStudioCatalog();
  const templates = catalog?.templates ?? [];

  function handleSelectTemplate(templateId: string) {
    setSelectedTemplateId(templateId);
    const matched = templates.find((item) => item.id === templateId);
    if (matched && !newDesc.trim()) {
      setNewDesc(matched.description);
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
      const selectedTemplate = templates.find(
        (item) => item.id === selectedTemplateId,
      );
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
        <Button onClick={() => setShowCreate(true)} size="sm">
          <Plus className="mr-1.5 h-4 w-4" />
          新建工作流
        </Button>
      </div>

      <div className="flex flex-wrap items-center gap-2">
        <input
          className="w-64 rounded-lg border border-border-subtle bg-canvas px-3 py-1.5 text-xs"
          onChange={(e) => setKeyword(e.target.value)}
          placeholder="搜索 slug 或名称…"
          value={keyword}
        />
        <select
          className="rounded-lg border border-border-subtle bg-canvas px-2.5 py-1.5 text-xs"
          onChange={(e) => setKindFilter(e.target.value)}
          value={kindFilter}
        >
          <option value="">全部类型</option>
          <option value="DECLARATIVE">DECLARATIVE</option>
          <option value="CODE">CODE</option>
        </select>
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

      {showCreate && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/40 p-4">
          <div className="w-full max-w-md rounded-2xl border border-border-subtle bg-canvas p-5 shadow-lg">
            <div className="text-sm font-semibold text-text-primary">
              新建声明式工作流
            </div>
            <div className="mt-4 flex flex-col gap-3 text-xs">
              <label className="flex flex-col gap-1">
                <span className="text-text-secondary">模板</span>
                <select
                  className="rounded-lg border border-border-subtle bg-canvas px-2.5 py-1.5"
                  onChange={(e) => handleSelectTemplate(e.target.value)}
                  value={selectedTemplateId}
                >
                  <option value="">空白工作流</option>
                  {templates.map((tpl) => (
                    <option key={tpl.id} value={tpl.id}>
                      {tpl.name}
                    </option>
                  ))}
                </select>
              </label>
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
