import { useState } from "react";

import { fetchStudioArtifact } from "../api";
import type { StudioCheckpointItem } from "../types";

export interface ChannelStateInspectorProps {
  checkpoint: StudioCheckpointItem | null;
}

export function ChannelStateInspector({
  checkpoint,
}: ChannelStateInspectorProps) {
  const [artifactText, setArtifactText] = useState<string | null>(null);
  const [artifactIdInput, setArtifactIdInput] = useState("");
  const [artifactError, setArtifactError] = useState<string | null>(null);

  async function handleLoadArtifact() {
    if (!artifactIdInput.trim()) return;
    try {
      setArtifactError(null);
      const res = await fetchStudioArtifact(artifactIdInput.trim());
      setArtifactText(res.text);
    } catch (err) {
      setArtifactError(err instanceof Error ? err.message : "加载 Artifact 失败");
    }
  }

  return (
    <div className="flex flex-col gap-3 rounded-xl border border-border-subtle bg-canvas p-3 text-xs">
      <div className="font-semibold text-text-primary">Channel 状态检查器</div>
      {!checkpoint ? (
        <div className="text-text-secondary">选择一个 Checkpoint 查看版本快照</div>
      ) : (
        <>
          <div className="grid grid-cols-2 gap-1 text-[11px] text-text-secondary">
            <span>ID: {checkpoint.checkpoint_id}</span>
            <span>Superstep: {checkpoint.superstep}</span>
            <span>NS: {checkpoint.checkpoint_ns || "ROOT"}</span>
            <span>Status: {checkpoint.status ?? "COMMITTED"}</span>
          </div>
          <div className="divide-y divide-border-subtle rounded-lg border border-border-subtle">
            {Object.entries(checkpoint.channel_versions ?? {}).map(
              ([ch, ver]) => (
                <div
                  className="flex items-center justify-between px-2.5 py-1.5"
                  key={ch}
                >
                  <span className="font-mono text-[11px] text-text-primary">
                    {ch}
                  </span>
                  <span className="rounded bg-surface-subtle px-1.5 py-0.5 font-mono text-[10px] text-text-secondary">
                    v{ver}
                  </span>
                </div>
              ),
            )}
          </div>
        </>
      )}

      <div className="border-t border-border-subtle pt-2">
        <div className="mb-1 text-[11px] text-text-secondary">
          按需展开 Artifact 原文
        </div>
        <div className="flex gap-1.5">
          <input
            className="min-w-0 flex-1 rounded-lg border border-border-subtle bg-canvas px-2 py-1 font-mono text-[11px]"
            onChange={(e) => setArtifactIdInput(e.target.value)}
            placeholder="art_..."
            value={artifactIdInput}
          />
          <button
            className="rounded-lg border border-border-subtle px-2.5 py-1 text-[11px] hover:bg-surface-subtle"
            onClick={() => void handleLoadArtifact()}
            type="button"
          >
            加载
          </button>
        </div>
        {artifactError && (
          <div className="mt-1 text-[11px] text-red-600">{artifactError}</div>
        )}
        {artifactText !== null && (
          <pre className="mt-2 max-h-[160px] overflow-auto rounded-lg bg-surface-subtle/50 p-2 font-mono text-[10px] text-text-primary">
            {artifactText}
          </pre>
        )}
      </div>
    </div>
  );
}
