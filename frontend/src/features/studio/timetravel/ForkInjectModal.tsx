import { useState } from "react";

import { Button } from "../../../shared/ui/Button";
import { forkStudioThread } from "../api";
import type { StudioCheckpointItem } from "../types";

export interface ForkInjectModalProps {
  threadId: string;
  checkpoint: StudioCheckpointItem;
  onClose: () => void;
  onForked: (runId: string | null, branchId: string) => void;
}

export function ForkInjectModal({
  threadId,
  checkpoint,
  onClose,
  onForked,
}: ForkInjectModalProps) {
  const [branchName, setBranchName] = useState(
    `debug-s${checkpoint.superstep}`,
  );
  const [patchText, setPatchText] = useState("{}");
  const [overrideModel, setOverrideModel] = useState("");
  const [overridePrompt, setOverridePrompt] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function handleSubmit() {
    let parsedPatch: Record<string, unknown>;
    try {
      parsedPatch = JSON.parse(patchText) as Record<string, unknown>;
    } catch {
      setError("state_patch JSON 格式无效");
      return;
    }
    try {
      setSubmitting(true);
      setError(null);
      const res = await forkStudioThread(threadId, {
        target_checkpoint_id: checkpoint.checkpoint_id,
        checkpoint_ns: checkpoint.checkpoint_ns || "",
        branch_name: branchName.trim() || undefined,
        state_patch: parsedPatch,
        override_model_profile_id: overrideModel.trim() || undefined,
        override_prompt_version_id: overridePrompt.trim() || undefined,
        resume_immediately: true,
      });
      onForked(res.run_id, res.branch_id);
      onClose();
    } catch (err) {
      setError(err instanceof Error ? err.message : "分叉重跑失败");
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/40 p-4">
      <div className="w-full max-w-md rounded-2xl border border-border-subtle bg-canvas p-5 shadow-lg">
        <div className="text-sm font-semibold text-text-primary">
          状态注入并分叉重跑
        </div>
        <div className="mt-1 font-mono text-[11px] text-text-secondary">
          基点: {checkpoint.checkpoint_id} (S{checkpoint.superstep} ·{" "}
          {checkpoint.checkpoint_ns || "ROOT"})
        </div>
        <div className="mt-4 flex flex-col gap-3 text-xs">
          <label className="flex flex-col gap-1">
            <span className="text-text-secondary">调试分支名称</span>
            <input
              className="rounded-lg border border-border-subtle bg-canvas px-2.5 py-1.5"
              onChange={(e) => setBranchName(e.target.value)}
              value={branchName}
            />
          </label>
          <label className="flex flex-col gap-1">
            <span className="text-text-secondary">覆盖模型 Profile ID（可选）</span>
            <input
              className="rounded-lg border border-border-subtle bg-canvas px-2.5 py-1.5 font-mono"
              onChange={(e) => setOverrideModel(e.target.value)}
              placeholder="留空则沿用原模型"
              value={overrideModel}
            />
          </label>
          <label className="flex flex-col gap-1">
            <span className="text-text-secondary">覆盖 Prompt 版本 ID（可选）</span>
            <input
              className="rounded-lg border border-border-subtle bg-canvas px-2.5 py-1.5 font-mono"
              onChange={(e) => setOverridePrompt(e.target.value)}
              placeholder="留空则沿用原版本"
              value={overridePrompt}
            />
          </label>
          <label className="flex flex-col gap-1">
            <span className="text-text-secondary">Channel state_patch (JSON)</span>
            <textarea
              className="min-h-[120px] rounded-lg border border-border-subtle bg-surface-subtle/30 p-2 font-mono text-[11px]"
              onChange={(e) => setPatchText(e.target.value)}
              value={patchText}
            />
          </label>
          {error && <div className="text-red-600">{error}</div>}
        </div>
        <div className="mt-5 flex justify-end gap-2">
          <Button onClick={onClose} size="sm" variant="secondary">
            取消
          </Button>
          <Button disabled={submitting} onClick={() => void handleSubmit()} size="sm">
            {submitting ? "提交中…" : "分叉并重跑"}
          </Button>
        </div>
      </div>
    </div>
  );
}
