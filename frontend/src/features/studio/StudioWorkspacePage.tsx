import type { Connection } from "@xyflow/react";
import {
  ArrowLeft,
  GitFork,
  LayoutTemplate,
  Play,
  RotateCcw,
  Save,
  UploadCloud,
} from "lucide-react";
import { useEffect, useId, useState } from "react";
import { Link, useParams } from "react-router-dom";
import { toast } from "sonner";

import { Badge } from "../../shared/ui/Badge";
import { Button } from "../../shared/ui/Button";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "../../shared/ui/Select";
import {
  activateStudioVersion,
  publishStudioDraft,
  saveStudioDraft,
} from "./api";
import { TestRunDialog } from "./TestRunDialog";
import { applyTemplateToSpec } from "./templates";
import { ChannelStateInspector } from "./debugger/ChannelStateInspector";
import { LiveTopologyView } from "./debugger/LiveTopologyView";
import { SuperstepTimeline } from "./debugger/SuperstepTimeline";
import { DiagnosticsDrawer } from "./editor/DiagnosticsDrawer";
import { GraphCanvas } from "./editor/GraphCanvas";
import { JsonSpecEditor } from "./editor/JsonSpecEditor";
import { NodeInspector } from "./editor/NodeInspector";
import { NodePalette } from "./editor/NodePalette";
import {
  useRunTraceStream,
  useStudioCatalog,
  useStudioCheckpointDiff,
  useStudioGraphDetail,
  useStudioRuns,
  useStudioTraceSnapshot,
} from "./hooks";
import { CheckpointImportDrawer } from "../evals/CheckpointImportDrawer";
import { ForkReplayWizardModal } from "../evals/ForkReplayWizardModal";
import { BranchCompareSplitView } from "./timetravel/BranchCompareSplitView";
import { CheckpointTreePanel } from "./timetravel/CheckpointTreePanel";
import { ForkInjectModal } from "./timetravel/ForkInjectModal";
import { StateDiffViewer } from "./timetravel/StateDiffViewer";
import type {
  GraphDiagnostic,
  GraphSpec,
  NodeCatalogEntry,
  NodeSpec,
  StudioCheckpointItem,
} from "./types";

type WorkspaceTab = "editor" | "debug" | "timetravel";

const NO_RUN_VALUE = "__none__";

export function StudioWorkspacePage() {
  const { graphId } = useParams();
  const applyTemplateSelectId = useId();
  const [selectedVersionId, setSelectedVersionId] = useState<string | null>(null);
  const { data: catalog } = useStudioCatalog();
  const { data: detail, refetch } = useStudioGraphDetail(graphId, selectedVersionId);
  const { data: runsData, refetch: refetchRuns } = useStudioRuns(graphId);

  const [tab, setTab] = useState<WorkspaceTab>("editor");
  const [editorMode, setEditorMode] = useState<"canvas" | "json">("canvas");
  const [draftSpec, setDraftSpec] = useState<GraphSpec | null>(null);
  const [diagnostics, setDiagnostics] = useState<GraphDiagnostic[]>([]);
  const [selectedNodeId, setSelectedNodeId] = useState<string | null>(null);
  const [activeRunId, setActiveRunId] = useState<string | null>(null);
  const [compareRunId, setCompareRunId] = useState<string | null>(null);
  const [selectedCheckpoint, setSelectedCheckpoint] =
    useState<StudioCheckpointItem | null>(null);
  const [showForkModal, setShowForkModal] = useState(false);
  const [showTestRunDialog, setShowTestRunDialog] = useState(false);
  const [showApplyTemplateModal, setShowApplyTemplateModal] = useState(false);
  const [applyTemplateId, setApplyTemplateId] = useState("");
  const [showEvalImportModal, setShowEvalImportModal] = useState(false);
  const [showEvalAbModal, setShowEvalAbModal] = useState(false);

  const traceStream = useRunTraceStream(activeRunId);
  const { data: traceSnapshot } = useStudioTraceSnapshot(activeRunId);
  const { data: compareSnapshot } = useStudioTraceSnapshot(compareRunId);
  const { data: checkpointDiff, isFetching: diffLoading } =
    useStudioCheckpointDiff(
      selectedCheckpoint?.checkpoint_id ?? null,
      selectedCheckpoint?.checkpoint_ns ?? "",
    );

  useEffect(() => {
    const ver = detail?.selected_version;
    if (ver) {
      setDraftSpec(ver.spec);
      setDiagnostics(ver.diagnostics ?? []);
    }
  }, [detail?.selected_version]);

  useEffect(() => {
    if (!activeRunId && runsData?.items?.[0]?.id) {
      setActiveRunId(runsData.items[0].id);
    }
  }, [activeRunId, runsData]);

  const readOnly = detail?.kind === "CODE";
  const selectedVersion = detail?.selected_version;
  const canActivateVersion =
    !readOnly &&
    selectedVersion?.status === "PUBLISHED" &&
    selectedVersion.id !== detail?.active_version_id;
  const selectedNode =
    draftSpec?.nodes.find((n) => n.id === selectedNodeId) ?? null;
  const errorCount = diagnostics.filter((d) => d.severity === "ERROR").length;

  async function handleSaveDraft() {
    if (!graphId || !draftSpec) return;
    try {
      const res = await saveStudioDraft(graphId, {
        spec: draftSpec,
        ui_layout: draftSpec.ui_layout ?? {},
      });
      setDiagnostics(res.diagnostics);
      await refetch();
      toast.success(res.valid ? "草稿已保存且校验通过" : "草稿已保存（存在校验问题）");
    } catch (err) {
      toast.error(err instanceof Error ? err.message : "保存草稿失败");
    }
  }

  async function handlePublish() {
    if (!graphId) return;
    try {
      const res = await publishStudioDraft(graphId, "Studio publish");
      setDiagnostics(res.diagnostics);
      await refetch();
      toast.success(`已发布版本 v${res.version_no}`);
    } catch (err) {
      toast.error(err instanceof Error ? err.message : "发布失败");
    }
  }

  async function handleActivateVersion() {
    if (!graphId || !selectedVersion) return;
    try {
      await activateStudioVersion(graphId, selectedVersion.id);
      await refetch();
      toast.success(`已回滚激活版本 v${selectedVersion.version_no}`);
    } catch (err) {
      toast.error(err instanceof Error ? err.message : "激活版本失败");
    }
  }

  function handleApplyTemplate() {
    if (!draftSpec) return;
    const tpl = (catalog?.templates ?? []).find((t) => t.id === applyTemplateId);
    if (!tpl) return;
    setDraftSpec(applyTemplateToSpec(draftSpec, tpl));
    setSelectedNodeId(null);
    setShowApplyTemplateModal(false);
    setApplyTemplateId("");
    toast.success(`已套用模板「${tpl.name}」，请保存草稿`);
  }

  function handleAddNode(entry: NodeCatalogEntry) {
    if (!draftSpec || readOnly) return;
    const newId = `${entry.type.replace(/_node$/, "")}_${draftSpec.nodes.length + 1}`;
    const node: NodeSpec = {
      id: newId,
      type: entry.type,
      label: entry.label,
      config: { ...(entry.default_config ?? {}) },
    };
    setDraftSpec({ ...draftSpec, nodes: [...draftSpec.nodes, node] });
    setSelectedNodeId(newId);
  }

  function handleConnectEdge(conn: Connection) {
    if (!draftSpec || readOnly || !conn.source || !conn.target) return;
    const nextEdge = {
      id: `e_${draftSpec.edges.length + 1}`,
      from: conn.source,
      to: conn.target,
      kind: "STATIC" as const,
    };
    setDraftSpec({ ...draftSpec, edges: [...draftSpec.edges, nextEdge] });
  }

  if (!detail || !draftSpec) {
    return (
      <div className="p-6 text-xs text-text-secondary">正在加载工作台…</div>
    );
  }

  const runOptions = runsData?.items ?? [];
  const runSelectValue =
    activeRunId && runOptions.some((run) => run.id === activeRunId)
      ? activeRunId
      : (runOptions[0]?.id ?? NO_RUN_VALUE);
  const compareRunSelectValue =
    compareRunId && runOptions.some((run) => run.id === compareRunId)
      ? compareRunId
      : NO_RUN_VALUE;

  return (
    <div className="flex h-full flex-col gap-3 px-5 py-4">
      <div className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-border-subtle bg-canvas px-4 py-2.5">
        <div className="flex items-center gap-3">
          <Link
            className="inline-flex items-center gap-1 text-xs text-text-secondary hover:text-text-primary"
            to="/admin/studio"
          >
            <ArrowLeft className="h-3.5 w-3.5" />
            返回
          </Link>
          <div>
            <div className="flex items-center gap-2 text-sm font-semibold text-text-primary">
              {detail.name}
              <Badge variant={readOnly ? "info" : "brand"}>{detail.kind}</Badge>
              {errorCount > 0 && <Badge variant="danger">{errorCount} 错误</Badge>}
            </div>
            <div className="font-mono text-[10px] text-text-secondary">
              {detail.slug}
            </div>
          </div>
        </div>

        <div className="flex flex-wrap items-center gap-2">
          <Select
            disabled={detail.versions.length === 0}
            onValueChange={setSelectedVersionId}
            value={detail.selected_version?.id ?? ""}
          >
            <SelectTrigger aria-label="选择版本" className="w-48">
              <SelectValue placeholder="选择版本" />
            </SelectTrigger>
            <SelectContent>
              {detail.versions.map((v) => (
                <SelectItem key={v.id} value={v.id}>
                  v{v.version_no} ({v.status})
                </SelectItem>
              ))}
            </SelectContent>
          </Select>

          {canActivateVersion && (
            <Button
              onClick={() => void handleActivateVersion()}
              size="sm"
              variant="secondary"
            >
              <RotateCcw className="mr-1 h-3.5 w-3.5" />
              激活此版本
            </Button>
          )}

          <div className="flex rounded-lg border border-border-subtle p-0.5 text-xs">
            {(
              [
                ["editor", "编排与发布"],
                ["debug", "实时调试"],
                ["timetravel", "Time-Travel"],
              ] as const
            ).map(([key, label]) => (
              <button
                className={`rounded-md px-2.5 py-1 transition ${
                  tab === key
                    ? "bg-brand text-white"
                    : "text-text-secondary hover:text-text-primary"
                }`}
                key={key}
                onClick={() => setTab(key)}
                type="button"
              >
                {label}
              </button>
            ))}
          </div>

          {!readOnly && (
            <>
              <Button onClick={() => void handleSaveDraft()} size="sm" variant="secondary">
                <Save className="mr-1 h-3.5 w-3.5" />
                保存
              </Button>
              <Button onClick={() => void handlePublish()} size="sm">
                <UploadCloud className="mr-1 h-3.5 w-3.5" />
                发布
              </Button>
            </>
          )}
          <Button onClick={() => setShowTestRunDialog(true)} size="sm" variant="secondary">
            <Play className="mr-1 h-3.5 w-3.5" />
            试运行
          </Button>
        </div>
      </div>

      {tab === "editor" && (
        <div className="flex min-h-0 flex-1 flex-col gap-3">
          <div className="flex items-center justify-between">
            <div className="flex gap-1 text-xs">
              <button
                className={`rounded-md px-2.5 py-1 ${editorMode === "canvas" ? "bg-surface-subtle font-medium text-text-primary" : "text-text-secondary"}`}
                onClick={() => setEditorMode("canvas")}
                type="button"
              >
                画布视图
              </button>
              <button
                className={`rounded-md px-2.5 py-1 ${editorMode === "json" ? "bg-surface-subtle font-medium text-text-primary" : "text-text-secondary"}`}
                onClick={() => setEditorMode("json")}
                type="button"
              >
                JSON 源码
              </button>
            </div>
            {!readOnly && (catalog?.templates?.length ?? 0) > 0 && (
              <Button
                onClick={() => {
                  setApplyTemplateId(catalog?.templates?.[0]?.id ?? "");
                  setShowApplyTemplateModal(true);
                }}
                size="sm"
                variant="secondary"
              >
                <LayoutTemplate className="mr-1.5 h-3.5 w-3.5" />
                套用模板
              </Button>
            )}
          </div>

          {editorMode === "canvas" ? (
            <div className="grid min-h-[440px] flex-1 grid-cols-1 gap-3 lg:grid-cols-[200px_1fr_300px]">
              <NodePalette
                disabled={readOnly}
                entries={catalog?.nodes ?? []}
                onAddNode={handleAddNode}
              />
              <GraphCanvas
                diagnostics={diagnostics}
                onConnectEdge={handleConnectEdge}
                onSelectNode={setSelectedNodeId}
                onUpdateLayout={(positions) =>
                  setDraftSpec({
                    ...draftSpec,
                    ui_layout: { ...(draftSpec.ui_layout ?? {}), nodes: positions },
                  })
                }
                readOnly={readOnly}
                selectedNodeId={selectedNodeId}
                spec={draftSpec}
              />
              <NodeInspector
                allNodeIds={draftSpec.nodes.map((n) => n.id)}
                catalog={catalog}
                isEntry={draftSpec.entry_node === selectedNode?.id}
                node={selectedNode}
                onChangeNode={(updated) =>
                  setDraftSpec({
                    ...draftSpec,
                    nodes: draftSpec.nodes.map((n) =>
                      n.id === updated.id ? updated : n,
                    ),
                  })
                }
                onDeleteNode={(id) => {
                  setDraftSpec({
                    ...draftSpec,
                    nodes: draftSpec.nodes.filter((n) => n.id !== id),
                    edges: draftSpec.edges.filter(
                      (e) => e.from !== id && e.to !== id,
                    ),
                  });
                  setSelectedNodeId(null);
                }}
                onSetEntry={(id) => setDraftSpec({ ...draftSpec, entry_node: id })}
                readOnly={readOnly}
              />
            </div>
          ) : (
            <JsonSpecEditor
              onApply={(next) => {
                setDraftSpec(next);
                setEditorMode("canvas");
              }}
              readOnly={readOnly}
              spec={draftSpec}
            />
          )}

          <DiagnosticsDrawer
            diagnostics={diagnostics}
            onSelectNode={(id) => {
              setEditorMode("canvas");
              setSelectedNodeId(id);
            }}
          />
        </div>
      )}

      {tab === "debug" && (
        <div className="flex min-h-0 flex-1 flex-col gap-3">
          <div className="flex flex-wrap items-center gap-2 text-xs">
            <span className="text-text-secondary">运行记录:</span>
            <Select
              onValueChange={(value) =>
                setActiveRunId(value === NO_RUN_VALUE ? null : value)
              }
              value={runSelectValue}
            >
              <SelectTrigger
                aria-label="选择运行记录"
                className="w-72 font-mono"
              >
                <SelectValue placeholder="暂无运行记录" />
              </SelectTrigger>
              <SelectContent>
                {runOptions.length === 0 && (
                  <SelectItem value={NO_RUN_VALUE}>暂无运行记录</SelectItem>
                )}
                {runOptions.map((r) => (
                  <SelectItem key={r.id} value={r.id}>
                    {r.id} ({r.status})
                  </SelectItem>
                ))}
              </SelectContent>
            </Select>
          </div>
          <div className="grid min-h-[460px] flex-1 grid-cols-1 gap-3 lg:grid-cols-[1fr_320px]">
            <LiveTopologyView
              checkpoints={traceSnapshot?.checkpoints ?? []}
              connected={traceStream.connected}
              liveStatuses={traceStream.nodeStatuses}
              onSelectCheckpoint={setSelectedCheckpoint}
              spec={traceSnapshot?.spec?.nodes ? traceSnapshot.spec : draftSpec}
            />
            <div className="flex flex-col gap-3 overflow-y-auto">
              <SuperstepTimeline
                events={traceStream.events}
                metrics={traceSnapshot?.step_metrics ?? []}
              />
              <ChannelStateInspector
                checkpoint={
                  selectedCheckpoint ??
                  traceSnapshot?.checkpoints?.at(-1) ??
                  null
                }
              />
            </div>
          </div>
        </div>
      )}

      {tab === "timetravel" && (
        <div className="flex flex-col gap-3">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex flex-wrap items-center gap-2 text-xs">
              <span className="text-text-secondary">基线 Run:</span>
              <Select
                onValueChange={(value) =>
                  setActiveRunId(value === NO_RUN_VALUE ? null : value)
                }
                value={runSelectValue}
              >
                <SelectTrigger
                  aria-label="基线 Run"
                  className="w-72 font-mono"
                >
                  <SelectValue placeholder="暂无运行" />
                </SelectTrigger>
                <SelectContent>
                  {runOptions.length === 0 && (
                    <SelectItem value={NO_RUN_VALUE}>暂无运行</SelectItem>
                  )}
                  {runOptions.map((r) => (
                    <SelectItem key={r.id} value={r.id}>
                      {r.id} ({r.status})
                    </SelectItem>
                  ))}
                </SelectContent>
              </Select>
              <span className="text-text-secondary">对照 Run:</span>
              <Select
                onValueChange={(value) =>
                  setCompareRunId(value === NO_RUN_VALUE ? null : value)
                }
                value={compareRunSelectValue}
              >
                <SelectTrigger aria-label="对照 Run" className="w-72 font-mono">
                  <SelectValue placeholder="不对比" />
                </SelectTrigger>
                <SelectContent>
                  <SelectItem value={NO_RUN_VALUE}>不对比</SelectItem>
                  {runOptions.map((r) => (
                    <SelectItem key={r.id} value={r.id}>
                      {r.id} ({r.status})
                    </SelectItem>
                  ))}
                </SelectContent>
              </Select>
            </div>
            {selectedCheckpoint && traceSnapshot?.thread_id && (
              <Button onClick={() => setShowForkModal(true)} size="sm">
                <GitFork className="mr-1.5 h-3.5 w-3.5" />
                状态注入分叉
              </Button>
            )}
          </div>
          <div className="grid grid-cols-1 gap-3 lg:grid-cols-[260px_1fr]">
            <CheckpointTreePanel
              checkpoints={traceSnapshot?.checkpoints ?? []}
              onExportToEval={(ck) => {
                setSelectedCheckpoint(ck);
                setShowEvalImportModal(true);
              }}
              onSelect={setSelectedCheckpoint}
              onStartAbEval={(ck) => {
                setSelectedCheckpoint(ck);
                setShowEvalAbModal(true);
              }}
              selectedId={selectedCheckpoint?.checkpoint_id ?? null}
            />
            <StateDiffViewer diff={checkpointDiff ?? null} loading={diffLoading} />
          </div>
          <BranchCompareSplitView
            leftMetrics={traceSnapshot?.step_metrics ?? []}
            leftTitle={`基线分支 (${activeRunId ?? "-"})`}
            rightMetrics={compareSnapshot?.step_metrics ?? []}
            rightTitle={`对照分支 (${compareRunId ?? "未选择"})`}
          />
        </div>
      )}

      {showTestRunDialog && graphId && (
        <TestRunDialog
          activeVersionId={detail.active_version_id}
          catalog={catalog}
          draftSpec={draftSpec}
          graphId={graphId}
          onClose={() => setShowTestRunDialog(false)}
          onPublished={async (nextDiagnostics) => {
            setDiagnostics(nextDiagnostics);
            await refetch();
          }}
          onRunCreated={async (res) => {
            setActiveRunId(res.run_id);
            setTab("debug");
            await refetchRuns();
            toast.success(`已创建试运行 ${res.run_id}`);
          }}
          readOnly={readOnly}
          versions={detail.versions}
        />
      )}

      {showApplyTemplateModal && (
        <div
          aria-modal="true"
          className="fixed inset-0 z-50 flex items-center justify-center bg-black/40 p-4"
          role="dialog"
        >
          <div className="w-full max-w-md rounded-2xl border border-border-subtle bg-canvas p-5 shadow-xl">
            <div className="text-sm font-semibold text-text-primary">
              从内置模板套用
            </div>
            <p className="mt-1 text-xs text-text-secondary">
              套用后将替换当前草稿的节点、连线、通道与入口配置，保留当前图的 slug 与名称。
            </p>
            <div className="mt-3 flex flex-col gap-1 text-xs">
              <label
                className="text-text-secondary"
                htmlFor={applyTemplateSelectId}
              >
                选择模板
              </label>
              <Select onValueChange={setApplyTemplateId} value={applyTemplateId}>
                <SelectTrigger id={applyTemplateSelectId}>
                  <SelectValue placeholder="选择模板" />
                </SelectTrigger>
                <SelectContent>
                  {(catalog?.templates ?? []).map((tpl) => (
                    <SelectItem key={tpl.id} value={tpl.id}>
                      {tpl.name}
                    </SelectItem>
                  ))}
                </SelectContent>
              </Select>
            </div>
            <div className="mt-5 flex justify-end gap-2">
              <Button
                onClick={() => setShowApplyTemplateModal(false)}
                size="sm"
                variant="secondary"
              >
                取消
              </Button>
              <Button
                disabled={!applyTemplateId}
                onClick={handleApplyTemplate}
                size="sm"
              >
                确认套用
              </Button>
            </div>
          </div>
        </div>
      )}

      {showForkModal && selectedCheckpoint && traceSnapshot?.thread_id && (
        <ForkInjectModal
          checkpoint={selectedCheckpoint}
          onClose={() => setShowForkModal(false)}
          onForked={(newRunId) => {
            if (newRunId) {
              setCompareRunId(activeRunId);
              setActiveRunId(newRunId);
              setTab("debug");
            }
            void refetchRuns();
            toast.success("已创建调试分叉");
          }}
          threadId={traceSnapshot.thread_id}
        />
      )}

      {selectedCheckpoint && traceSnapshot?.thread_id && (
        <>
          <CheckpointImportDrawer
            defaultCheckpointId={selectedCheckpoint.checkpoint_id}
            defaultCheckpointNs={selectedCheckpoint.checkpoint_ns}
            defaultThreadId={traceSnapshot.thread_id}
            onImported={(snap) => {
              toast.success(`已导出 Eval 快照 ${snap.id}`);
            }}
            onOpenChange={setShowEvalImportModal}
            open={showEvalImportModal}
          />
          <ForkReplayWizardModal
            defaultCheckpointId={selectedCheckpoint.checkpoint_id}
            defaultGraphVersionId={traceSnapshot.graph_version_id ?? ""}
            defaultThreadId={traceSnapshot.thread_id}
            onCreated={(exp) => {
              toast.success(`已启动 A/B 分叉评测 ${exp.id}`);
            }}
            onOpenChange={setShowEvalAbModal}
            open={showEvalAbModal}
          />
        </>
      )}
    </div>
  );
}
