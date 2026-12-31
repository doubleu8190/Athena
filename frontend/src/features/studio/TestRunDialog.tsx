import { Play, UploadCloud, X } from "lucide-react";
import { useId, useState } from "react";

import { Button } from "../../shared/ui/Button";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "../../shared/ui/Select";
import {
  createStudioTestRun,
  publishStudioDraft,
  saveStudioDraft,
} from "./api";
import type {
  GraphDiagnostic,
  GraphSpec,
  StudioCatalogResponse,
  StudioGraphVersionSummary,
  StudioTestRunResponse,
} from "./types";

export interface TestRunDialogProps {
  graphId: string;
  activeVersionId: string | null;
  readOnly: boolean;
  versions: StudioGraphVersionSummary[];
  draftSpec: GraphSpec;
  catalog?: StudioCatalogResponse;
  onClose: () => void;
  onPublished?: (diagnostics: GraphDiagnostic[]) => Promise<void> | void;
  onRunCreated: (result: StudioTestRunResponse) => Promise<void> | void;
}

export function TestRunDialog({
  graphId,
  activeVersionId,
  readOnly,
  versions,
  draftSpec,
  catalog,
  onClose,
  onPublished,
  onRunCreated,
}: TestRunDialogProps) {
  const versionSelectId = useId();
  const modelSelectId = useId();
  const publishedVersions = versions.filter((v) => v.status === "PUBLISHED");
  const defaultVersionId =
    activeVersionId ?? publishedVersions[0]?.id ?? "";
  const [selectedVersionId, setSelectedVersionId] = useState(defaultVersionId);
  const [modelProfileId, setModelProfileId] = useState(
    () =>
      catalog?.model_profiles?.find((m) => m.is_default)?.id ??
      catalog?.model_profiles?.[0]?.id ??
      "",
  );
  const [inputMode, setInputMode] = useState<"text" | "json">("text");
  const [messageText, setMessageText] = useState("请执行当前工作流并给出结论。");
  const [jsonText, setJsonText] = useState('{\n  "message": "请执行当前工作流并给出结论。"\n}');
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const needsPublish = !readOnly && !selectedVersionId;

  function parseInputPayload(): Record<string, unknown> {
    if (inputMode === "text") {
      return { message: messageText.trim() };
    }
    const parsed: unknown = JSON.parse(jsonText);
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      throw new Error("自定义 JSON 必须是对象");
    }
    return parsed as Record<string, unknown>;
  }

  async function handleStartRun() {
    let input: Record<string, unknown>;
    try {
      input = parseInputPayload();
    } catch (err) {
      setError(err instanceof Error ? err.message : "输入参数格式错误");
      return;
    }

    try {
      setSubmitting(true);
      setError(null);
      let versionToRun = selectedVersionId || undefined;

      if (needsPublish) {
        const saved = await saveStudioDraft(graphId, {
          spec: draftSpec,
          ui_layout: draftSpec.ui_layout ?? {},
        });
        if (!saved.valid) {
          const firstErr = saved.diagnostics.find((d) => d.severity === "ERROR");
          setError(
            firstErr
              ? `草稿校验失败：${firstErr.message}`
              : "草稿存在校验错误，请修复后再发布并试运行",
          );
          await onPublished?.(saved.diagnostics);
          return;
        }
        const published = await publishStudioDraft(
          graphId,
          "Publish for test run",
        );
        versionToRun = published.version_id;
        setSelectedVersionId(published.version_id);
        await onPublished?.(published.diagnostics);
      }

      const created = await createStudioTestRun(graphId, {
        version_id: versionToRun,
        model_profile_id: modelProfileId || undefined,
        input,
      });
      await onRunCreated(created);
      onClose();
    } catch (err) {
      setError(err instanceof Error ? err.message : "发起试运行失败");
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <div
      aria-labelledby="test-run-dialog-title"
      aria-modal="true"
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/40 p-4"
      role="dialog"
    >
      <div className="w-full max-w-lg rounded-2xl border border-border-subtle bg-canvas shadow-xl">
        <div className="flex items-center justify-between border-b border-border-subtle px-5 py-3.5">
          <h2
            className="text-sm font-semibold text-text-primary"
            id="test-run-dialog-title"
          >
            发起试运行
          </h2>
          <button
            aria-label="关闭弹窗"
            className="rounded-lg p-1 text-text-secondary hover:bg-surface-subtle hover:text-text-primary"
            onClick={onClose}
            type="button"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <div className="flex flex-col gap-3 px-5 py-4 text-xs">
          {needsPublish && (
            <div
              className="rounded-lg border border-amber-500/30 bg-amber-500/10 px-3 py-2 text-amber-800"
              role="status"
            >
              当前工作流尚未发布版本。点击「发布并试运行」将先保存并发布草稿，再启动试运行。
            </div>
          )}

          {publishedVersions.length > 0 && (
            <div className="flex flex-col gap-1">
              <label className="text-text-secondary" htmlFor={versionSelectId}>
                运行版本
              </label>
              <Select
                onValueChange={setSelectedVersionId}
                value={selectedVersionId}
              >
                <SelectTrigger id={versionSelectId}>
                  <SelectValue placeholder="选择运行版本" />
                </SelectTrigger>
                <SelectContent>
                {publishedVersions.map((v) => (
                  <SelectItem key={v.id} value={v.id}>
                    v{v.version_no}
                    {v.id === activeVersionId ? " (当前活跃)" : ""}
                  </SelectItem>
                ))}
                </SelectContent>
              </Select>
            </div>
          )}

          {(catalog?.model_profiles?.length ?? 0) > 0 && (
            <div className="flex flex-col gap-1">
              <label className="text-text-secondary" htmlFor={modelSelectId}>
                运行模型
              </label>
              <Select
                onValueChange={setModelProfileId}
                value={modelProfileId}
              >
                <SelectTrigger id={modelSelectId}>
                  <SelectValue placeholder="选择运行模型" />
                </SelectTrigger>
                <SelectContent>
                {(catalog?.model_profiles ?? []).map((m) => (
                  <SelectItem key={m.id} value={m.id}>
                    {m.name} ({m.model}){m.is_default ? "（默认）" : ""}
                  </SelectItem>
                ))}
                </SelectContent>
              </Select>
            </div>
          )}

          <div className="flex flex-col gap-1.5">
            <div className="flex items-center justify-between">
              <span className="text-text-secondary">测试输入</span>
              <div className="flex rounded-md border border-border-subtle p-0.5 text-[11px]">
                <button
                  className={`rounded px-2 py-0.5 ${inputMode === "text" ? "bg-surface-subtle font-medium text-text-primary" : "text-text-secondary"}`}
                  onClick={() => setInputMode("text")}
                  type="button"
                >
                  文本消息
                </button>
                <button
                  className={`rounded px-2 py-0.5 ${inputMode === "json" ? "bg-surface-subtle font-medium text-text-primary" : "text-text-secondary"}`}
                  onClick={() => setInputMode("json")}
                  type="button"
                >
                  自定义 JSON
                </button>
              </div>
            </div>
            {inputMode === "text" ? (
              <textarea
                aria-label="测试消息"
                className="min-h-[96px] rounded-lg border border-border-subtle bg-canvas px-2.5 py-2"
                onChange={(e) => setMessageText(e.target.value)}
                placeholder="输入用于测试的用户需求…"
                value={messageText}
              />
            ) : (
              <textarea
                aria-label="测试输入 JSON"
                className="min-h-[120px] rounded-lg border border-border-subtle bg-canvas px-2.5 py-2 font-mono text-[11px]"
                onChange={(e) => setJsonText(e.target.value)}
                value={jsonText}
              />
            )}
          </div>

          {error && (
            <div className="text-red-600" role="alert">
              {error}
            </div>
          )}
        </div>

        <div className="flex justify-end gap-2 border-t border-border-subtle px-5 py-3">
          <Button onClick={onClose} size="sm" variant="secondary">
            取消
          </Button>
          <Button
            disabled={submitting}
            onClick={() => void handleStartRun()}
            size="sm"
          >
            {needsPublish ? (
              <>
                <UploadCloud className="mr-1.5 h-3.5 w-3.5" />
                {submitting ? "发布并启动中…" : "发布并试运行"}
              </>
            ) : (
              <>
                <Play className="mr-1.5 h-3.5 w-3.5" />
                {submitting ? "启动中…" : "开始试运行"}
              </>
            )}
          </Button>
        </div>
      </div>
    </div>
  );
}
