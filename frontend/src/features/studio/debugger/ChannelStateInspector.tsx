import { useEffect, useState } from "react";

import { fetchStudioArtifact, fetchStudioCheckpointDiff } from "../api";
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
  const [channelValues, setChannelValues] = useState<Record<string, unknown>>(
    {},
  );
  const [expandedChannels, setExpandedChannels] = useState<
    Record<string, boolean>
  >({});
  const [loadingValues, setLoadingValues] = useState(false);
  const [valuesLoadedForKey, setValuesLoadedForKey] = useState<string | null>(
    null,
  );
  const [valuesError, setValuesError] = useState<string | null>(null);

  const ckKey = checkpoint
    ? `${checkpoint.checkpoint_ns || ""}::${checkpoint.checkpoint_id}`
    : null;

  useEffect(() => {
    setChannelValues({});
    setExpandedChannels({});
    setValuesLoadedForKey(null);
    setValuesError(null);
  }, [ckKey]);

  async function ensureChannelValuesLoaded() {
    if (!checkpoint || !ckKey || valuesLoadedForKey === ckKey) {
      return;
    }
    try {
      setLoadingValues(true);
      setValuesError(null);
      const diff = await fetchStudioCheckpointDiff(
        checkpoint.checkpoint_id,
        checkpoint.checkpoint_ns || "",
      );
      const loaded: Record<string, unknown> = {};
      for (const entry of diff.diffs ?? []) {
        loaded[entry.channel] = entry.after;
      }
      setChannelValues(loaded);
      setValuesLoadedForKey(ckKey);
    } catch (err) {
      setValuesError(
        err instanceof Error ? err.message : "加载 Channel 状态失败",
      );
    } finally {
      setLoadingValues(false);
    }
  }

  async function toggleChannel(ch: string) {
    const nextExpanded = !expandedChannels[ch];
    setExpandedChannels((prev) => ({ ...prev, [ch]: nextExpanded }));
    if (nextExpanded) {
      await ensureChannelValuesLoaded();
    }
  }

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
      <div className="flex items-center justify-between gap-2">
        <div className="font-semibold text-text-primary">Channel 状态检查器</div>
        {checkpoint && (
          <button
            className="rounded border border-border-subtle px-2 py-0.5 text-[10px] text-text-secondary hover:bg-surface-subtle"
            disabled={loadingValues}
            onClick={() => void ensureChannelValuesLoaded()}
            type="button"
          >
            {loadingValues
              ? "加载中..."
              : valuesLoadedForKey === ckKey
                ? "已加载状态值"
                : "加载全部状态值"}
          </button>
        )}
      </div>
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
          {valuesError && (
            <div className="text-[11px] text-red-600">{valuesError}</div>
          )}
          <div className="divide-y divide-border-subtle rounded-lg border border-border-subtle">
            {Object.entries(checkpoint.channel_versions ?? {}).map(
              ([ch, ver]) => {
                const isOpen = Boolean(expandedChannels[ch]);
                const hasVal = Object.prototype.hasOwnProperty.call(
                  channelValues,
                  ch,
                );
                return (
                  <div className="flex flex-col" key={ch}>
                    <button
                      className="flex w-full items-center justify-between px-2.5 py-1.5 text-left hover:bg-surface-subtle/40"
                      onClick={() => void toggleChannel(ch)}
                      type="button"
                    >
                      <span className="font-mono text-[11px] text-text-primary">
                        {isOpen ? "▾ " : "▸ "}
                        {ch}
                      </span>
                      <span className="rounded bg-surface-subtle px-1.5 py-0.5 font-mono text-[10px] text-text-secondary">
                        v{ver}
                      </span>
                    </button>
                    {isOpen && (
                      <pre className="max-h-[180px] overflow-auto border-t border-border-subtle bg-surface-subtle/40 px-2.5 py-1.5 font-mono text-[10px] text-text-primary">
                        {loadingValues && !hasVal
                          ? "加载中..."
                          : hasVal
                            ? JSON.stringify(channelValues[ch], null, 2)
                            : "(无状态快照)"}
                      </pre>
                    )}
                  </div>
                );
              },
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
