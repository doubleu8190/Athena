import { useEffect, useState } from "react";
import {
  Badge,
  Button,
  Dialog,
  DialogBody,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  InlineAlert,
  Input,
} from "../../shared/ui";
import {
  createCheckpointSnapshot,
  previewCheckpointSnapshot,
} from "./api";
import type {
  EvalCaseGraderDef,
  EvalCheckpointPreviewResponse,
  EvalCheckpointSnapshotResponse,
} from "./model";

export interface CheckpointImportDrawerProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  defaultThreadId?: string;
  defaultCheckpointId?: string;
  defaultCheckpointNs?: string;
  datasetId?: string | null;
  onImported?: (snapshot: EvalCheckpointSnapshotResponse) => void;
}

export function CheckpointImportDrawer({
  open,
  onOpenChange,
  defaultThreadId = "",
  defaultCheckpointId = "",
  defaultCheckpointNs = "",
  datasetId,
  onImported,
}: CheckpointImportDrawerProps) {
  const [threadId, setThreadId] = useState(defaultThreadId);
  const [checkpointId, setCheckpointId] = useState(defaultCheckpointId);
  const [checkpointNs, setCheckpointNs] = useState(defaultCheckpointNs);
  const [caseKey, setCaseKey] = useState("");
  const [title, setTitle] = useState("");
  const [applyRedaction, setApplyRedaction] = useState(true);
  const [preview, setPreview] = useState<EvalCheckpointPreviewResponse | null>(
    null,
  );
  const [selectedGraders, setSelectedGraders] = useState<EvalCaseGraderDef[]>(
    [],
  );
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);

  useEffect(() => {
    if (open) {
      setThreadId(defaultThreadId);
      setCheckpointId(defaultCheckpointId);
      setCheckpointNs(defaultCheckpointNs);
      setPreview(null);
      setError(null);
    }
  }, [open, defaultThreadId, defaultCheckpointId, defaultCheckpointNs]);

  async function handlePreview() {
    setError(null);
    setLoading(true);
    try {
      const res = await previewCheckpointSnapshot({
        thread_id: threadId.trim(),
        checkpoint_id: checkpointId.trim(),
        checkpoint_ns: checkpointNs.trim(),
        apply_redaction: applyRedaction,
      });
      setPreview(res);
      setSelectedGraders(res.suggested_graders ?? []);
    } catch (e) {
      setError(e instanceof Error ? e.message : "预览 Checkpoint 失败");
    } finally {
      setLoading(false);
    }
  }

  async function handleImport() {
    setError(null);
    setLoading(true);
    try {
      const snap = await createCheckpointSnapshot({
        thread_id: threadId.trim(),
        checkpoint_id: checkpointId.trim(),
        checkpoint_ns: checkpointNs.trim(),
        apply_redaction: applyRedaction,
        dataset_id: datasetId ?? undefined,
        case_key: caseKey.trim() || undefined,
        title: title.trim() || undefined,
        graders: selectedGraders,
      });
      onImported?.(snap);
      onOpenChange(false);
    } catch (e) {
      setError(e instanceof Error ? e.message : "导入快照失败");
    } finally {
      setLoading(false);
    }
  }

  return (
    <Dialog onOpenChange={onOpenChange} open={open}>
      <DialogContent className="max-w-2xl">
        <DialogHeader>
          <DialogTitle>导入 Checkpoint 脱敏快照</DialogTitle>
          <DialogDescription>
            固化指定 Superstep 的 Channel 状态、Artifact 与子图快照，回放时在隔离 EVAL 线程执行。
          </DialogDescription>
        </DialogHeader>
        <DialogBody className="flex flex-col gap-3">
          {error ? <InlineAlert variant="danger">{error}</InlineAlert> : null}
          <div className="grid grid-cols-3 gap-2">
            <Input
              onChange={(e) => setThreadId(e.target.value)}
              placeholder="Thread ID"
              value={threadId}
            />
            <Input
              onChange={(e) => setCheckpointId(e.target.value)}
              placeholder="Checkpoint ID"
              value={checkpointId}
            />
            <Input
              onChange={(e) => setCheckpointNs(e.target.value)}
              placeholder="命名空间（可选）"
              value={checkpointNs}
            />
          </div>
          <div className="grid grid-cols-2 gap-2">
            <Input
              onChange={(e) => setCaseKey(e.target.value)}
              placeholder="用例 Key（可选）"
              value={caseKey}
            />
            <Input
              onChange={(e) => setTitle(e.target.value)}
              placeholder="用例标题（可选）"
              value={title}
            />
          </div>
          <div className="flex items-center justify-between">
            <label className="flex items-center gap-2 text-xs text-text-secondary">
              <input
                checked={applyRedaction}
                onChange={(e) => setApplyRedaction(e.target.checked)}
                type="checkbox"
              />
              启用 PII 自动脱敏（邮箱/手机号/身份证/密钥）
            </label>
            <Button
              disabled={loading || !threadId.trim() || !checkpointId.trim()}
              onClick={handlePreview}
              size="sm"
              variant="secondary"
            >
              脱敏预览
            </Button>
          </div>
          {preview ? (
            <div className="flex flex-col gap-2 rounded-lg border border-border-subtle bg-surface-subtle/30 p-3 text-xs">
              <div className="flex flex-wrap items-center gap-2">
                <Badge variant="neutral">S{preview.superstep}</Badge>
                <Badge variant="neutral">{preview.graph_version_id}</Badge>
                <Badge variant="neutral">
                  Channels: {Object.keys(preview.channels).length}
                </Badge>
                <Badge variant="neutral">Artifacts: {preview.artifacts.length}</Badge>
                <Badge variant="neutral">
                  Subgraphs: {preview.subgraph_namespaces.length}
                </Badge>
              </div>
              {preview.redaction_hits.length > 0 ? (
                <div className="text-[11px] text-amber-700">
                  脱敏命中：
                  {preview.redaction_hits
                    .map((h) => `${h.type}(${h.count})`)
                    .join("、")}
                </div>
              ) : (
                <div className="text-[11px] text-text-secondary">
                  未命中 PII 脱敏规则
                </div>
              )}
              <div className="max-h-40 overflow-auto rounded bg-canvas p-2 font-mono text-[11px]">
                {JSON.stringify(preview.channels, null, 2)}
              </div>
              {selectedGraders.length > 0 ? (
                <div className="text-[11px] text-text-secondary">
                  推荐轨迹断言：{selectedGraders.map((g) => g.name).join("、")}
                </div>
              ) : null}
            </div>
          ) : null}
        </DialogBody>
        <DialogFooter>
          <Button onClick={() => onOpenChange(false)} variant="ghost">
            取消
          </Button>
          <Button
            disabled={loading || !threadId.trim() || !checkpointId.trim()}
            onClick={handleImport}
          >
            固化并导入快照
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
