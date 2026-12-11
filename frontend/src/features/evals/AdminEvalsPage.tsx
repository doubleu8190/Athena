import {
  CheckCircle2,
  Download,
  FlaskConical,
  Import,
  Play,
  Plus,
  Trash2,
  UploadCloud,
  XCircle,
} from "lucide-react";
import { useEffect, useState } from "react";

import { formatDateTime } from "../../shared/lib/format";
import {
  ADMIN_CARD_ACTIONS_CLASS,
  ADMIN_CARD_CLASS,
  ADMIN_CARD_HEADING_CLASS,
  ADMIN_CARD_LIST_CLASS,
  ADMIN_DATA_COUNT_CLASS,
  ADMIN_DETAIL_GRID_CLASS,
  ADMIN_MUTED_CLASS,
  ADMIN_SECTION_CLASS,
  ADMIN_SECTION_HEADING_CLASS,
  ADMIN_TITLE_LINE_CLASS,
  Badge,
  Button,
  Dialog,
  DialogBody,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  EmptyState,
  InlineAlert,
  Input,
  PAGE_DESC_CLASS,
  PAGE_HEADING_CLASS,
  PAGE_HEADING_COPY_CLASS,
  PAGE_LOADING_CLASS,
  PAGE_SHELL_CLASS,
  PAGE_TITLE_CLASS,
  Textarea,
  cn,
} from "../../shared/ui";
import { adminErrorMessage } from "../admin/errorMessages";
import { downloadEvalRunReport } from "./api";
import {
  useCancelEvalRunMutation,
  useCreateEvalCaseMutation,
  useCreateEvalDatasetMutation,
  useCreateEvalRunMutation,
  useDeleteEvalCaseMutation,
  useDeleteEvalDatasetMutation,
  useEvalCases,
  useEvalCostReport,
  useEvalDatasets,
  useEvalRuns,
  useEvalTrialDetail,
  useEvalTrials,
  useImportSessionCaseMutation,
  usePreviewSessionImportMutation,
  usePublishEvalDatasetMutation,
  useSubmitHumanReviewMutation,
} from "./hooks";
import {
  evalRunStatusBadge,
  formatPercent,
  formatUsd,
  type EvalCaseGraderDef,
  type EvalCaseSeverity,
  type EvalDataset,
  type EvalRun,
  type EvalTrialDetailResponse,
  type EvalTrialReviewFilter,
  type SessionImportPreviewResponse,
} from "./model";

type EvalsTab = "datasets" | "runs" | "reports";

function triggerBrowserDownload(blob: Blob, filename: string) {
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  a.remove();
  URL.revokeObjectURL(url);
}

export function AdminEvalsPage() {
  const [activeTab, setActiveTab] = useState<EvalsTab>("datasets");
  const [selectedDatasetId, setSelectedDatasetId] = useState<string | null>(null);
  const [selectedRunId, setSelectedRunId] = useState<string | null>(null);
  const [selectedTrialId, setSelectedTrialId] = useState<string | null>(null);
  const [trialFilter, setTrialFilter] = useState<EvalTrialReviewFilter>("all");
  const [reportDays, setReportDays] = useState<number>(30);
  const [reportDatasetId, setReportDatasetId] = useState<string>("");
  const [exportError, setExportError] = useState<string | null>(null);

  const [createDatasetOpen, setCreateDatasetOpen] = useState(false);
  const [createCaseOpen, setCreateCaseOpen] = useState(false);
  const [importSessionOpen, setImportSessionOpen] = useState(false);
  const [createRunOpen, setCreateRunOpen] = useState(false);

  const datasetsQuery = useEvalDatasets(1);
  const datasets = datasetsQuery.data?.items ?? [];
  const activeDataset: EvalDataset | null =
    datasets.find((d) => d.id === selectedDatasetId) ?? datasets[0] ?? null;

  const casesQuery = useEvalCases(activeDataset?.id ?? null);
  const runsQuery = useEvalRuns();
  const runs = runsQuery.data?.items ?? [];
  const activeRun: EvalRun | null =
    runs.find((r) => r.id === selectedRunId) ?? runs[0] ?? null;
  const trialsQuery = useEvalTrials(activeRun?.id ?? null, trialFilter);
  const trialDetailQuery = useEvalTrialDetail(selectedTrialId);

  const deleteDatasetMutation = useDeleteEvalDatasetMutation();
  const publishDatasetMutation = usePublishEvalDatasetMutation();
  const deleteCaseMutation = useDeleteEvalCaseMutation();
  const cancelRunMutation = useCancelEvalRunMutation();

  async function handleExportRunReport(
    runId: string,
    format: "markdown" | "junit",
  ) {
    setExportError(null);
    try {
      const file = await downloadEvalRunReport(runId, format);
      triggerBrowserDownload(file.blob, file.filename);
    } catch (err) {
      setExportError(adminErrorMessage(err));
    }
  }

  return (
    <div className={PAGE_SHELL_CLASS}>
      <header className={PAGE_HEADING_CLASS}>
        <div className={PAGE_HEADING_COPY_CLASS}>
          <h1 className={PAGE_TITLE_CLASS}>评测系统</h1>
          <p className={PAGE_DESC_CLASS}>
            管理端到端 Agent 评测集版本快照，发起多轮回归实验并查看规则与 LLM Judge 评分报告。
          </p>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <Button
            type="button"
            variant={activeTab === "datasets" ? "primary" : "secondary"}
            onClick={() => setActiveTab("datasets")}
          >
            评测集与用例
          </Button>
          <Button
            type="button"
            variant={activeTab === "runs" ? "primary" : "secondary"}
            onClick={() => setActiveTab("runs")}
          >
            实验运行与报告
          </Button>
          <Button
            type="button"
            variant={activeTab === "reports" ? "primary" : "secondary"}
            onClick={() => setActiveTab("reports")}
          >
            成本与校准报表
          </Button>
          <Button
            type="button"
            variant="primary"
            onClick={() => setCreateRunOpen(true)}
            disabled={datasets.length === 0}
          >
            <Play className="h-4 w-4" aria-hidden="true" />
            发起评测
          </Button>
        </div>
      </header>

      {activeTab === "datasets" ? (
        <div className="grid gap-6 lg:grid-cols-[320px_1fr]">
          {/* 左侧评测集列表 */}
          <section className={ADMIN_SECTION_CLASS}>
            <div className={ADMIN_SECTION_HEADING_CLASS}>
              <div>
                <h2 className="text-sm font-semibold text-text-primary">评测集</h2>
                <span className={ADMIN_DATA_COUNT_CLASS}>共 {datasets.length} 个</span>
              </div>
              <Button
                type="button"
                size="sm"
                onClick={() => setCreateDatasetOpen(true)}
              >
                <Plus className="h-3.5 w-3.5" aria-hidden="true" />
                新建
              </Button>
            </div>

            {datasetsQuery.isLoading ? (
              <p className={PAGE_LOADING_CLASS}>加载评测集中…</p>
            ) : datasets.length === 0 ? (
              <EmptyState
                icon="book"
                title="暂无评测集"
                description="创建一个评测集并添加端到端对话用例。"
              />
            ) : (
              <ul className={ADMIN_CARD_LIST_CLASS}>
                {datasets.map((ds) => {
                  const isSelected = activeDataset?.id === ds.id;
                  return (
                    <li key={ds.id}>
                      <div
                        role="button"
                        tabIndex={0}
                        onClick={() => setSelectedDatasetId(ds.id)}
                        onKeyDown={(e) => {
                          if (e.key === "Enter" || e.key === " ") {
                            e.preventDefault();
                            setSelectedDatasetId(ds.id);
                          }
                        }}
                        className={cn(
                          ADMIN_CARD_CLASS,
                          "cursor-pointer transition-colors",
                          isSelected && "border-brand bg-brand/5",
                        )}
                      >
                        <div className={ADMIN_CARD_HEADING_CLASS}>
                          <div className={ADMIN_TITLE_LINE_CLASS}>
                            <span className="font-medium text-text-primary">
                              {ds.name}
                            </span>
                            <Badge variant="neutral">v{ds.latest_version_no}</Badge>
                            {ds.draft_dirty ? (
                              <Badge variant="warning">未发布</Badge>
                            ) : null}
                          </div>
                          <Button
                            type="button"
                            size="sm"
                            variant="ghost"
                            aria-label={`删除评测集 ${ds.name}`}
                            onClick={(e) => {
                              e.stopPropagation();
                              deleteDatasetMutation.mutate(ds.id);
                            }}
                          >
                            <Trash2 className="h-3.5 w-3.5" aria-hidden="true" />
                          </Button>
                        </div>
                        <p className="mt-1 font-mono text-xs text-text-muted">
                          {ds.slug}
                        </p>
                      </div>
                    </li>
                  );
                })}
              </ul>
            )}
          </section>

          {/* 右侧用例列表 */}
          <section className={ADMIN_SECTION_CLASS}>
            {activeDataset ? (
              <>
                <div className={ADMIN_SECTION_HEADING_CLASS}>
                  <div>
                    <h2 className="text-sm font-semibold text-text-primary">
                      {activeDataset.name} — 用例草稿
                    </h2>
                    <p className={ADMIN_MUTED_CLASS}>
                      {activeDataset.description || "无描述"} · 当前发布版本 v
                      {activeDataset.latest_version_no}
                    </p>
                  </div>
                  <div className={ADMIN_CARD_ACTIONS_CLASS}>
                    <Button
                      type="button"
                      size="sm"
                      variant="secondary"
                      onClick={() =>
                        publishDatasetMutation.mutate({
                          datasetId: activeDataset.id,
                          changelog: "手动发布快照",
                        })
                      }
                      disabled={publishDatasetMutation.isPending}
                    >
                      <UploadCloud className="h-3.5 w-3.5" aria-hidden="true" />
                      发布版本
                    </Button>
                    <Button
                      type="button"
                      size="sm"
                      variant="secondary"
                      onClick={() => setImportSessionOpen(true)}
                    >
                      <Import className="h-3.5 w-3.5" aria-hidden="true" />
                      从会话导入
                    </Button>
                    <Button
                      type="button"
                      size="sm"
                      onClick={() => setCreateCaseOpen(true)}
                    >
                      <Plus className="h-3.5 w-3.5" aria-hidden="true" />
                      添加用例
                    </Button>
                  </div>
                </div>

                {publishDatasetMutation.isError ? (
                  <InlineAlert variant="danger">
                    {adminErrorMessage(publishDatasetMutation.error)}
                  </InlineAlert>
                ) : null}

                {casesQuery.isLoading ? (
                  <p className={PAGE_LOADING_CLASS}>加载用例中…</p>
                ) : (casesQuery.data?.items ?? []).length === 0 ? (
                  <EmptyState
                    icon="book"
                    title="暂无测试用例"
                    description="点击右上角「添加用例」录入单轮或多轮对话及评分标准。"
                  />
                ) : (
                  <ul className={ADMIN_CARD_LIST_CLASS}>
                    {(casesQuery.data?.items ?? []).map((item) => (
                      <li key={item.id} className={ADMIN_CARD_CLASS}>
                        <div className={ADMIN_CARD_HEADING_CLASS}>
                          <div className={ADMIN_TITLE_LINE_CLASS}>
                            <span className="font-medium text-text-primary">
                              {item.title}
                            </span>
                            <Badge variant="neutral">{item.severity}</Badge>
                            {item.category ? (
                              <Badge variant="info">{item.category}</Badge>
                            ) : null}
                            {item.source_session_id ? (
                              <Badge variant="neutral">来源会话</Badge>
                            ) : null}
                          </div>
                          <Button
                            type="button"
                            size="sm"
                            variant="ghost"
                            aria-label={`删除用例 ${item.title}`}
                            onClick={() => deleteCaseMutation.mutate(item.id)}
                          >
                            <Trash2 className="h-3.5 w-3.5" aria-hidden="true" />
                          </Button>
                        </div>
                        <div className={ADMIN_DETAIL_GRID_CLASS}>
                          <div>
                            <span className={ADMIN_MUTED_CLASS}>Key: </span>
                            <span className="font-mono text-xs">{item.case_key}</span>
                          </div>
                          <div>
                            <span className={ADMIN_MUTED_CLASS}>轮次: </span>
                            <span>{item.turns.length} 轮</span>
                          </div>
                          <div>
                            <span className={ADMIN_MUTED_CLASS}>评分器: </span>
                            <span>{item.graders.length} 项</span>
                          </div>
                        </div>
                      </li>
                    ))}
                  </ul>
                )}
              </>
            ) : (
              <EmptyState
                icon="book"
                title="请选择或创建一个评测集"
                description="左侧选择评测集后即可管理其测试用例与版本快照。"
              />
            )}
          </section>
        </div>
      ) : activeTab === "runs" ? (
        <div className="space-y-6">
          {/* 实验 Run 列表 */}
          <section className={ADMIN_SECTION_CLASS}>
            <div className={ADMIN_SECTION_HEADING_CLASS}>
              <h2 className="text-sm font-semibold text-text-primary">实验运行记录</h2>
              <span className={ADMIN_DATA_COUNT_CLASS}>共 {runs.length} 次</span>
            </div>

            {exportError ? (
              <InlineAlert variant="danger">{exportError}</InlineAlert>
            ) : null}

            {runsQuery.isLoading ? (
              <p className={PAGE_LOADING_CLASS}>加载实验记录中…</p>
            ) : runs.length === 0 ? (
              <EmptyState
                icon="spark"
                title="暂无评测运行记录"
                description="点击右上角「发起评测」启动第一次端到端回归。"
              />
            ) : (
              <ul className={ADMIN_CARD_LIST_CLASS}>
                {runs.map((run) => {
                  const badge = evalRunStatusBadge(run.status);
                  const isSelected = activeRun?.id === run.id;
                  const m = run.summary_metrics ?? {};
                  return (
                    <li
                      key={run.id}
                      onClick={() => {
                        setSelectedRunId(run.id);
                        setSelectedTrialId(null);
                      }}
                      className={cn(
                        ADMIN_CARD_CLASS,
                        "cursor-pointer transition-colors",
                        isSelected && "border-brand bg-brand/5",
                      )}
                    >
                      <div className={ADMIN_CARD_HEADING_CLASS}>
                        <div className={ADMIN_TITLE_LINE_CLASS}>
                          <FlaskConical className="h-4 w-4 text-brand" aria-hidden="true" />
                          <span className="font-medium text-text-primary">{run.name}</span>
                          <Badge variant={badge.variant}>{badge.label}</Badge>
                          <Badge variant="neutral">x{run.trials_per_case}</Badge>
                        </div>
                        <div className={ADMIN_CARD_ACTIONS_CLASS}>
                          <Button
                            type="button"
                            size="sm"
                            variant="ghost"
                            onClick={(e) => {
                              e.stopPropagation();
                              void handleExportRunReport(run.id, "markdown");
                            }}
                          >
                            <Download className="h-3.5 w-3.5" aria-hidden="true" />
                            导出 Markdown
                          </Button>
                          <Button
                            type="button"
                            size="sm"
                            variant="ghost"
                            onClick={(e) => {
                              e.stopPropagation();
                              void handleExportRunReport(run.id, "junit");
                            }}
                          >
                            <Download className="h-3.5 w-3.5" aria-hidden="true" />
                            导出 JUnit XML
                          </Button>
                          {run.status === "QUEUED" || run.status === "RUNNING" ? (
                            <Button
                              type="button"
                              size="sm"
                              variant="secondary"
                              onClick={(e) => {
                                e.stopPropagation();
                                cancelRunMutation.mutate(run.id);
                              }}
                            >
                              取消
                            </Button>
                          ) : null}
                        </div>
                      </div>
                      <div className={ADMIN_DETAIL_GRID_CLASS}>
                        <div>
                          <span className={ADMIN_MUTED_CLASS}>通过率: </span>
                          <strong>{formatPercent(m.pass_rate)}</strong>
                          <span className={ADMIN_MUTED_CLASS}>
                            {" "}
                            ({m.passed_trials ?? 0}/{m.total_trials ?? 0})
                          </span>
                        </div>
                        <div>
                          <span className={ADMIN_MUTED_CLASS}>pass@k / pass^k: </span>
                          <span>
                            {formatPercent(m.case_pass_at_k)} / {formatPercent(m.case_pass_pow_k)}
                          </span>
                        </div>
                        <div>
                          <span className={ADMIN_MUTED_CLASS}>P95 延迟: </span>
                          <span>{m.p95_latency_ms ?? 0} ms</span>
                        </div>
                        <div>
                          <span className={ADMIN_MUTED_CLASS}>估算成本: </span>
                          <span>{formatUsd(m.total_cost_usd)}</span>
                        </div>
                        <div>
                          <span className={ADMIN_MUTED_CLASS}>人工复核 / 一致率: </span>
                          <span>
                            {m.human_reviewed_count ?? 0} /{" "}
                            {formatPercent(m.judge_human_agreement_rate)}
                          </span>
                        </div>
                        <div>
                          <span className={ADMIN_MUTED_CLASS}>创建时间: </span>
                          <span>{formatDateTime(run.created_at)}</span>
                        </div>
                      </div>
                    </li>
                  );
                })}
              </ul>
            )}
          </section>

          {/* Trial 列表与详情 */}
          {activeRun ? (
            <div className="grid gap-6 lg:grid-cols-[1fr_1fr]">
              <section className={ADMIN_SECTION_CLASS}>
                <div className={ADMIN_SECTION_HEADING_CLASS}>
                  <h2 className="text-sm font-semibold text-text-primary">
                    Trial 明细（{activeRun.name}）
                  </h2>
                  <select
                    aria-label="筛选 Trial"
                    className="h-8 rounded-lg border border-border-default bg-canvas px-2 text-xs"
                    value={trialFilter}
                    onChange={(e) => {
                      setTrialFilter(e.target.value as EvalTrialReviewFilter);
                      setSelectedTrialId(null);
                    }}
                  >
                    <option value="all">全部 Trial</option>
                    <option value="auto_failed">自动未通过</option>
                    <option value="borderline">边界分 (0.4~0.7)</option>
                    <option value="unreviewed">未人工复核</option>
                    <option value="reviewed">已人工复核</option>
                    <option value="disagreed">人工改判</option>
                  </select>
                </div>
                {trialsQuery.isLoading ? (
                  <p className={PAGE_LOADING_CLASS}>加载 Trial 中…</p>
                ) : (
                  <ul className={ADMIN_CARD_LIST_CLASS}>
                    {(trialsQuery.data?.items ?? []).map((t) => (
                      <li
                        key={t.id}
                        onClick={() => setSelectedTrialId(t.id)}
                        className={cn(
                          ADMIN_CARD_CLASS,
                          "cursor-pointer transition-colors",
                          selectedTrialId === t.id && "border-brand bg-brand/5",
                        )}
                      >
                        <div className={ADMIN_CARD_HEADING_CLASS}>
                          <div className={ADMIN_TITLE_LINE_CLASS}>
                            {t.final_passed === true ? (
                              <CheckCircle2 className="h-4 w-4 text-emerald-600" />
                            ) : t.final_passed === false ? (
                              <XCircle className="h-4 w-4 text-rose-600" />
                            ) : null}
                            <span className="font-medium text-text-primary">
                              {t.case_title || t.case_key}
                            </span>
                            <Badge variant="neutral">#{t.trial_index}</Badge>
                            {t.human_override_passed !== null &&
                            t.human_override_passed !== undefined ? (
                              <Badge
                                variant={
                                  t.auto_passed !== null &&
                                  t.human_override_passed !== t.auto_passed
                                    ? "warning"
                                    : "info"
                                }
                              >
                                {t.auto_passed !== null &&
                                t.human_override_passed !== t.auto_passed
                                  ? "人工改判"
                                  : "已复核"}
                              </Badge>
                            ) : null}
                          </div>
                          <Badge
                            variant={
                              t.final_passed === true
                                ? "success"
                                : t.final_passed === false
                                  ? "danger"
                                  : "neutral"
                            }
                          >
                            {t.status}
                          </Badge>
                        </div>
                        <p className="mt-1 text-xs text-text-muted">
                          自动分: {t.auto_score ?? "—"}
                          {t.human_override_score !== null &&
                          t.human_override_score !== undefined
                            ? ` · 人工分: ${t.human_override_score}`
                            : ""}{" "}
                          · 耗时: {t.latency_ms ?? 0} ms · Tokens:{" "}
                          {t.input_tokens + t.output_tokens}
                        </p>
                        {t.error_message ? (
                          <p className="mt-1 text-xs text-rose-600">{t.error_message}</p>
                        ) : null}
                      </li>
                    ))}
                  </ul>
                )}
              </section>

              <section className={ADMIN_SECTION_CLASS}>
                <div className={ADMIN_SECTION_HEADING_CLASS}>
                  <h2 className="text-sm font-semibold text-text-primary">
                    轨迹与评分详情
                  </h2>
                </div>
                {!selectedTrialId ? (
                  <EmptyState
                    icon="book"
                    title="选择一个 Trial"
                    description="点击左侧任意 Trial 查看对话记录、工具轨迹与 Grader 得分明细。"
                  />
                ) : trialDetailQuery.isLoading ? (
                  <p className={PAGE_LOADING_CLASS}>加载详情中…</p>
                ) : trialDetailQuery.data ? (
                  <div className="space-y-4">
                    <HumanReviewPanel detail={trialDetailQuery.data} />

                    <div className="space-y-2">
                      <h3 className="text-xs font-semibold uppercase tracking-wide text-text-muted">
                        评分器明细
                      </h3>
                      {trialDetailQuery.data.grader_results.length === 0 ? (
                        <p className={ADMIN_MUTED_CLASS}>无评分器明细</p>
                      ) : (
                        trialDetailQuery.data.grader_results.map((gr) => (
                          <div key={gr.id} className={ADMIN_CARD_CLASS}>
                            <div className={ADMIN_CARD_HEADING_CLASS}>
                              <span className="font-medium text-text-primary">
                                {gr.grader_name} ({gr.grader_type})
                              </span>
                              <Badge variant={gr.passed ? "success" : "danger"}>
                                {gr.score} / {gr.max_score}
                              </Badge>
                            </div>
                            {gr.reasoning ? (
                              <p className="mt-1 text-xs text-text-secondary">
                                {gr.reasoning}
                              </p>
                            ) : null}
                          </div>
                        ))
                      )}
                    </div>

                    <div className="space-y-2">
                      <h3 className="text-xs font-semibold uppercase tracking-wide text-text-muted">
                        工具调用轨迹 ({trialDetailQuery.data.tool_calls.length})
                      </h3>
                      {trialDetailQuery.data.tool_calls.map((tc) => (
                        <div key={tc.id} className={ADMIN_CARD_CLASS}>
                          <div className={ADMIN_CARD_HEADING_CLASS}>
                            <span className="font-mono text-xs">
                              {tc.model_name || tc.tool_id}
                            </span>
                            <div className="flex gap-1">
                              {tc.mocked ? <Badge variant="warning">MOCKED</Badge> : null}
                              <Badge variant="neutral">{tc.status}</Badge>
                            </div>
                          </div>
                        </div>
                      ))}
                    </div>

                    <div className="space-y-2">
                      <h3 className="text-xs font-semibold uppercase tracking-wide text-text-muted">
                        对话内容
                      </h3>
                      {trialDetailQuery.data.messages.map((msg) => (
                        <div key={msg.id} className={ADMIN_CARD_CLASS}>
                          <div className="mb-1 text-xs font-semibold text-text-muted">
                            {msg.role}
                          </div>
                          <p className="whitespace-pre-wrap text-xs text-text-primary">
                            {msg.content}
                          </p>
                        </div>
                      ))}
                    </div>
                  </div>
                ) : null}
              </section>
            </div>
          ) : null}
        </div>
      ) : (
        <CostReportsView
          datasets={datasets}
          days={reportDays}
          onDaysChange={setReportDays}
          datasetId={reportDatasetId}
          onDatasetIdChange={setReportDatasetId}
        />
      )}

      <CreateDatasetDialog
        open={createDatasetOpen}
        onOpenChange={setCreateDatasetOpen}
        onCreated={(ds) => setSelectedDatasetId(ds.id)}
      />

      {activeDataset ? (
        <>
          <CreateCaseDialog
            datasetId={activeDataset.id}
            open={createCaseOpen}
            onOpenChange={setCreateCaseOpen}
          />
          <ImportSessionDialog
            datasetId={activeDataset.id}
            open={importSessionOpen}
            onOpenChange={setImportSessionOpen}
          />
        </>
      ) : null}

      <CreateRunDialog
        datasets={datasets}
        defaultDatasetId={activeDataset?.id}
        open={createRunOpen}
        onOpenChange={setCreateRunOpen}
        onCreated={(run) => {
          setSelectedRunId(run.id);
          setActiveTab("runs");
        }}
      />
    </div>
  );
}

function CreateDatasetDialog({
  open,
  onOpenChange,
  onCreated,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onCreated: (dataset: EvalDataset) => void;
}) {
  const [slug, setSlug] = useState("");
  const [name, setName] = useState("");
  const [description, setDescription] = useState("");
  const mutation = useCreateEvalDatasetMutation();

  function handleSubmit(e: React.FormEvent) {
    e.preventDefault();
    mutation.mutate(
      { slug, name, description: description || undefined },
      {
        onSuccess: (created) => {
          setSlug("");
          setName("");
          setDescription("");
          onCreated(created);
          onOpenChange(false);
        },
      },
    );
  }

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>新建评测集</DialogTitle>
          <DialogDescription>创建用于组织测试用例和版本快照的评测集。</DialogDescription>
        </DialogHeader>
        <form onSubmit={handleSubmit}>
          <DialogBody className="space-y-3">
            {mutation.isError ? (
              <InlineAlert variant="danger">{adminErrorMessage(mutation.error)}</InlineAlert>
            ) : null}
            <div>
              <label className="mb-1 block text-xs font-medium">Slug（唯一英文标识）</label>
              <Input
                required
                placeholder="例如: athena-agent-smoke"
                value={slug}
                onChange={(e) => setSlug(e.target.value)}
              />
            </div>
            <div>
              <label className="mb-1 block text-xs font-medium">名称</label>
              <Input
                required
                placeholder="例如: Athena 核心回归集"
                value={name}
                onChange={(e) => setName(e.target.value)}
              />
            </div>
            <div>
              <label className="mb-1 block text-xs font-medium">描述</label>
              <Textarea
                rows={2}
                value={description}
                onChange={(e) => setDescription(e.target.value)}
              />
            </div>
          </DialogBody>
          <DialogFooter>
            <Button type="button" variant="secondary" onClick={() => onOpenChange(false)}>
              取消
            </Button>
            <Button type="submit" disabled={mutation.isPending}>
              创建
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

function CreateCaseDialog({
  datasetId,
  open,
  onOpenChange,
}: {
  datasetId: string;
  open: boolean;
  onOpenChange: (open: boolean) => void;
}) {
  const [caseKey, setCaseKey] = useState("");
  const [title, setTitle] = useState("");
  const [severity, setSeverity] = useState<EvalCaseSeverity>("normal");
  const [promptText, setPromptText] = useState("");
  const [keywords, setKeywords] = useState("");
  const [judgeRubric, setJudgeRubric] = useState("");
  const mutation = useCreateEvalCaseMutation();

  function handleSubmit(e: React.FormEvent) {
    e.preventDefault();
    const turns = promptText
      .split("\n---\n")
      .map((s) => s.trim())
      .filter(Boolean)
      .map((content) => ({ role: "user", content }));

    const graders: EvalCaseGraderDef[] = [];
    const kwList = keywords
      .split(",")
      .map((s) => s.trim())
      .filter(Boolean);
    if (kwList.length > 0) {
      graders.push({
        type: "rule",
        name: "contains_expected_keywords",
        rule: "contains_keywords",
        params: { keywords: kwList, match_all: true },
      });
    }
    if (judgeRubric.trim()) {
      graders.push({
        type: "llm_judge",
        name: "llm_rubric_judge",
        rubric: judgeRubric.trim(),
        pass_threshold: 0.7,
      });
    }

    mutation.mutate(
      {
        datasetId,
        input: {
          case_key: caseKey,
          title,
          severity,
          turns,
          graders,
        },
      },
      {
        onSuccess: () => {
          setCaseKey("");
          setTitle("");
          setPromptText("");
          setKeywords("");
          setJudgeRubric("");
          onOpenChange(false);
        },
      },
    );
  }

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent size="lg">
        <DialogHeader>
          <DialogTitle>添加测试用例</DialogTitle>
          <DialogDescription>
            多轮对话请用单独一行 <code>---</code> 分隔不同轮次的用户输入。
          </DialogDescription>
        </DialogHeader>
        <form onSubmit={handleSubmit}>
          <DialogBody className="space-y-3">
            {mutation.isError ? (
              <InlineAlert variant="danger">{adminErrorMessage(mutation.error)}</InlineAlert>
            ) : null}
            <div className="grid gap-3 sm:grid-cols-2">
              <div>
                <label className="mb-1 block text-xs font-medium">Case Key</label>
                <Input
                  required
                  placeholder="rag_policy_01"
                  value={caseKey}
                  onChange={(e) => setCaseKey(e.target.value)}
                />
              </div>
              <div>
                <label className="mb-1 block text-xs font-medium">严重度</label>
                <select
                  className="h-9 w-full rounded-lg border border-border-default bg-canvas px-3 text-sm"
                  value={severity}
                  onChange={(e) => setSeverity(e.target.value as EvalCaseSeverity)}
                >
                  <option value="normal">normal</option>
                  <option value="critical">critical</option>
                  <option value="smoke">smoke</option>
                </select>
              </div>
            </div>
            <div>
              <label className="mb-1 block text-xs font-medium">用例标题</label>
              <Input
                required
                placeholder="查询退货政策并回答"
                value={title}
                onChange={(e) => setTitle(e.target.value)}
              />
            </div>
            <div>
              <label className="mb-1 block text-xs font-medium">用户输入脚本</label>
              <Textarea
                required
                rows={4}
                placeholder="输入第一轮提问；多轮请用 --- 分隔"
                value={promptText}
                onChange={(e) => setPromptText(e.target.value)}
              />
            </div>
            <div>
              <label className="mb-1 block text-xs font-medium">
                期望包含关键词（逗号分隔，可选）
              </label>
              <Input
                placeholder="例如: 15天, 退货"
                value={keywords}
                onChange={(e) => setKeywords(e.target.value)}
              />
            </div>
            <div>
              <label className="mb-1 block text-xs font-medium">
                LLM Judge 评分标准 Rubric（可选）
              </label>
              <Textarea
                rows={3}
                placeholder="例如: 必须准确引用知识库政策，不得编造条款。"
                value={judgeRubric}
                onChange={(e) => setJudgeRubric(e.target.value)}
              />
            </div>
          </DialogBody>
          <DialogFooter>
            <Button type="button" variant="secondary" onClick={() => onOpenChange(false)}>
              取消
            </Button>
            <Button type="submit" disabled={mutation.isPending}>
              保存用例
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

function CreateRunDialog({
  datasets,
  defaultDatasetId,
  open,
  onOpenChange,
  onCreated,
}: {
  datasets: EvalDataset[];
  defaultDatasetId?: string;
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onCreated: (run: EvalRun) => void;
}) {
  const [datasetId, setDatasetId] = useState(defaultDatasetId ?? datasets[0]?.id ?? "");
  const [name, setName] = useState("");
  const [trialsPerCase, setTrialsPerCase] = useState(1);
  const [modelProfileId, setModelProfileId] = useState("");
  const mutation = useCreateEvalRunMutation();

  const effectiveDatasetId = datasetId || defaultDatasetId || datasets[0]?.id || "";

  function handleSubmit(e: React.FormEvent) {
    e.preventDefault();
    if (!effectiveDatasetId) {
      return;
    }
    mutation.mutate(
      {
        dataset_id: effectiveDatasetId,
        name: name.trim() || undefined,
        trials_per_case: trialsPerCase,
        target_config: modelProfileId.trim()
          ? { model_profile_id: modelProfileId.trim() }
          : {},
      },
      {
        onSuccess: (created) => {
          setName("");
          onCreated(created);
          onOpenChange(false);
        },
      },
    );
  }

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>发起评测实验</DialogTitle>
          <DialogDescription>
            若评测集草稿有未发布变更，系统将自动冻结生成新版本快照后执行。
          </DialogDescription>
        </DialogHeader>
        <form onSubmit={handleSubmit}>
          <DialogBody className="space-y-3">
            {mutation.isError ? (
              <InlineAlert variant="danger">{adminErrorMessage(mutation.error)}</InlineAlert>
            ) : null}
            <div>
              <label className="mb-1 block text-xs font-medium">评测集</label>
              <select
                className="h-9 w-full rounded-lg border border-border-default bg-canvas px-3 text-sm"
                value={effectiveDatasetId}
                onChange={(e) => setDatasetId(e.target.value)}
              >
                {datasets.map((ds) => (
                  <option key={ds.id} value={ds.id}>
                    {ds.name} (v{ds.latest_version_no})
                  </option>
                ))}
              </select>
            </div>
            <div>
              <label className="mb-1 block text-xs font-medium">实验名称</label>
              <Input
                placeholder="例如: Prompt v2 回归验证"
                value={name}
                onChange={(e) => setName(e.target.value)}
              />
            </div>
            <div className="grid gap-3 sm:grid-cols-2">
              <div>
                <label className="mb-1 block text-xs font-medium">每用例采样次数 (1-10)</label>
                <Input
                  type="number"
                  min={1}
                  max={10}
                  value={trialsPerCase}
                  onChange={(e) => setTrialsPerCase(Number(e.target.value) || 1)}
                />
              </div>
              <div>
                <label className="mb-1 block text-xs font-medium">
                  覆写模型 Profile ID（可选）
                </label>
                <Input
                  placeholder="留空则使用默认模型"
                  value={modelProfileId}
                  onChange={(e) => setModelProfileId(e.target.value)}
                />
              </div>
            </div>
          </DialogBody>
          <DialogFooter>
            <Button type="button" variant="secondary" onClick={() => onOpenChange(false)}>
              取消
            </Button>
            <Button type="submit" disabled={mutation.isPending || !effectiveDatasetId}>
              开始评测
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

function HumanReviewPanel({ detail }: { detail: EvalTrialDetailResponse }) {
  const trial = detail.trial;
  const initialPassed = trial.human_override_passed ?? trial.auto_passed ?? true;
  const initialScore =
    trial.human_override_score ?? trial.auto_score ?? (initialPassed ? 1 : 0);

  const [passed, setPassed] = useState<boolean>(initialPassed);
  const [scoreText, setScoreText] = useState<string>(String(initialScore));
  const [reasoning, setReasoning] = useState<string>("");
  const [savedNotice, setSavedNotice] = useState(false);

  const mutation = useSubmitHumanReviewMutation();

  useEffect(() => {
    const nextPassed = trial.human_override_passed ?? trial.auto_passed ?? true;
    const nextScore =
      trial.human_override_score ?? trial.auto_score ?? (nextPassed ? 1 : 0);
    setPassed(nextPassed);
    setScoreText(String(nextScore));
    setReasoning("");
    setSavedNotice(false);
  }, [
    trial.id,
    trial.human_override_passed,
    trial.human_override_score,
    trial.auto_passed,
    trial.auto_score,
  ]);

  function handleSubmit(e: React.FormEvent) {
    e.preventDefault();
    const parsedScore = Number(scoreText);
    const validScore =
      scoreText.trim() !== "" &&
      !Number.isNaN(parsedScore) &&
      parsedScore >= 0 &&
      parsedScore <= 1
        ? parsedScore
        : undefined;
    mutation.mutate(
      {
        trialId: trial.id,
        input: {
          passed,
          score: validScore,
          reasoning: reasoning.trim() || undefined,
        },
      },
      {
        onSuccess: () => {
          setSavedNotice(true);
        },
      },
    );
  }

  return (
    <form
      onSubmit={handleSubmit}
      className={cn(ADMIN_CARD_CLASS, "space-y-3 border-brand/30 bg-brand/5")}
    >
      <div className={ADMIN_CARD_HEADING_CLASS}>
        <span className="text-xs font-semibold uppercase tracking-wide text-text-primary">
          人工复核与校准
        </span>
        <span className="text-xs text-text-muted">
          自动分: {trial.auto_score ?? "—"} (
          {trial.auto_passed === true
            ? "通过"
            : trial.auto_passed === false
              ? "未通过"
              : "未判定"}
          )
        </span>
      </div>

      {mutation.isError ? (
        <InlineAlert variant="danger">{adminErrorMessage(mutation.error)}</InlineAlert>
      ) : null}
      {savedNotice ? (
        <InlineAlert variant="success">人工复核已保存，并已更新 Judge 一致率统计。</InlineAlert>
      ) : null}

      <div className="flex flex-wrap items-center gap-3">
        <div className="flex items-center gap-1.5">
          <Button
            type="button"
            size="sm"
            variant={passed ? "primary" : "secondary"}
            onClick={() => {
              setPassed(true);
              if (scoreText === "0" || scoreText === "0.0") {
                setScoreText("1");
              }
            }}
          >
            判定通过
          </Button>
          <Button
            type="button"
            size="sm"
            variant={!passed ? "primary" : "secondary"}
            onClick={() => {
              setPassed(false);
              if (scoreText === "1" || scoreText === "1.0") {
                setScoreText("0");
              }
            }}
          >
            判定失败
          </Button>
        </div>

        <div className="flex items-center gap-2">
          <label
            htmlFor="human-review-score"
            className="text-xs font-medium text-text-secondary"
          >
            复核分 (0-1)
          </label>
          <Input
            id="human-review-score"
            type="number"
            min={0}
            max={1}
            step={0.05}
            className="h-8 w-24 text-xs"
            value={scoreText}
            onChange={(e) => setScoreText(e.target.value)}
          />
        </div>
      </div>

      <div>
        <Textarea
          rows={2}
          placeholder="填写人工复核评语或改判原因（可选，用于后续校准 Judge Rubric）"
          value={reasoning}
          onChange={(e) => setReasoning(e.target.value)}
        />
      </div>

      <div className="flex justify-end">
        <Button type="submit" size="sm" disabled={mutation.isPending}>
          提交人工复核
        </Button>
      </div>
    </form>
  );
}

function ImportSessionDialog({
  datasetId,
  open,
  onOpenChange,
}: {
  datasetId: string;
  open: boolean;
  onOpenChange: (open: boolean) => void;
}) {
  const [sessionId, setSessionId] = useState("");
  const [preview, setPreview] = useState<SessionImportPreviewResponse | null>(null);
  const [caseKey, setCaseKey] = useState("");
  const [title, setTitle] = useState("");
  const [severity, setSeverity] = useState<EvalCaseSeverity>("normal");
  const [turnsText, setTurnsText] = useState("");

  const previewMutation = usePreviewSessionImportMutation();
  const importMutation = useImportSessionCaseMutation();

  function handlePreview() {
    if (!sessionId.trim()) {
      return;
    }
    previewMutation.mutate(sessionId.trim(), {
      onSuccess: (data) => {
        setPreview(data);
        setCaseKey(data.suggested_case_key);
        setTitle(data.suggested_title);
        setTurnsText(data.turns.map((t) => t.content).join("\n---\n"));
      },
    });
  }

  function handleImport(e: React.FormEvent) {
    e.preventDefault();
    if (!preview) {
      return;
    }
    const turns = turnsText
      .split("\n---\n")
      .map((s) => s.trim())
      .filter(Boolean)
      .map((content) => ({ role: "user", content }));

    importMutation.mutate(
      {
        datasetId,
        input: {
          session_id: preview.session_id,
          case_key: caseKey.trim() || undefined,
          title: title.trim() || undefined,
          severity,
          context_setup: preview.context_setup,
          turns: turns.length > 0 ? turns : preview.turns,
          graders: preview.suggested_graders,
          apply_redaction: true,
        },
      },
      {
        onSuccess: () => {
          setSessionId("");
          setPreview(null);
          setCaseKey("");
          setTitle("");
          setTurnsText("");
          onOpenChange(false);
        },
      },
    );
  }

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent size="lg">
        <DialogHeader>
          <DialogTitle>从线上会话脱敏导入用例</DialogTitle>
          <DialogDescription>
            自动检测并脱敏手机号、邮箱、身份证号、API Key 等敏感字段，生成可编辑的评测用例草稿。
          </DialogDescription>
        </DialogHeader>
        <form onSubmit={handleImport}>
          <DialogBody className="space-y-3">
            {previewMutation.isError ? (
              <InlineAlert variant="danger">
                {adminErrorMessage(previewMutation.error)}
              </InlineAlert>
            ) : null}
            {importMutation.isError ? (
              <InlineAlert variant="danger">
                {adminErrorMessage(importMutation.error)}
              </InlineAlert>
            ) : null}

            <div className="flex items-end gap-2">
              <div className="flex-1">
                <label className="mb-1 block text-xs font-medium">线上会话 ID</label>
                <Input
                  required
                  placeholder="例如: sess_01..."
                  value={sessionId}
                  onChange={(e) => setSessionId(e.target.value)}
                />
              </div>
              <Button
                type="button"
                variant="secondary"
                onClick={handlePreview}
                disabled={previewMutation.isPending || !sessionId.trim()}
              >
                拉取并脱敏预览
              </Button>
            </div>

            {preview ? (
              <div className="space-y-3 border-t border-border-default pt-3">
                <div className="flex flex-wrap items-center gap-1.5">
                  <span className="text-xs font-medium text-text-muted">脱敏命中:</span>
                  {preview.redactions.length === 0 ? (
                    <Badge variant="neutral">未检测到敏感信息</Badge>
                  ) : (
                    preview.redactions.map((hit) => (
                      <Badge key={`${hit.type}-${hit.placeholder}`} variant="warning">
                        {hit.type} x{hit.count}
                      </Badge>
                    ))
                  )}
                  {preview.observed_tools.length > 0 ? (
                    <span className="ml-2 text-xs text-text-muted">
                      观测工具: {preview.observed_tools.join(", ")}
                    </span>
                  ) : null}
                </div>

                <div className="grid gap-3 sm:grid-cols-2">
                  <div>
                    <label className="mb-1 block text-xs font-medium">Case Key</label>
                    <Input
                      required
                      value={caseKey}
                      onChange={(e) => setCaseKey(e.target.value)}
                    />
                  </div>
                  <div>
                    <label className="mb-1 block text-xs font-medium">严重度</label>
                    <select
                      className="h-9 w-full rounded-lg border border-border-default bg-canvas px-3 text-sm"
                      value={severity}
                      onChange={(e) => setSeverity(e.target.value as EvalCaseSeverity)}
                    >
                      <option value="normal">normal</option>
                      <option value="critical">critical</option>
                      <option value="smoke">smoke</option>
                    </select>
                  </div>
                </div>

                <div>
                  <label className="mb-1 block text-xs font-medium">用例标题（已脱敏）</label>
                  <Input
                    required
                    value={title}
                    onChange={(e) => setTitle(e.target.value)}
                  />
                </div>

                <div>
                  <label className="mb-1 block text-xs font-medium">
                    脱敏后用户输入轮次（多轮以 --- 分隔）
                  </label>
                  <Textarea
                    required
                    rows={5}
                    value={turnsText}
                    onChange={(e) => setTurnsText(e.target.value)}
                  />
                </div>
              </div>
            ) : null}
          </DialogBody>
          <DialogFooter>
            <Button type="button" variant="secondary" onClick={() => onOpenChange(false)}>
              取消
            </Button>
            <Button type="submit" disabled={!preview || importMutation.isPending}>
              导入为用例
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

function CostReportsView({
  datasets,
  days,
  onDaysChange,
  datasetId,
  onDatasetIdChange,
}: {
  datasets: EvalDataset[];
  days: number;
  onDaysChange: (days: number) => void;
  datasetId: string;
  onDatasetIdChange: (datasetId: string) => void;
}) {
  const reportQuery = useEvalCostReport(days, datasetId || undefined);
  const report = reportQuery.data;

  return (
    <div className="space-y-6">
      <section className={ADMIN_SECTION_CLASS}>
        <div className={ADMIN_SECTION_HEADING_CLASS}>
          <div>
            <h2 className="text-sm font-semibold text-text-primary">
              评测成本与消耗报表
            </h2>
            <p className={ADMIN_MUTED_CLASS}>
              统计指定时间窗口内的 Token 消耗、估算成本（USD）及每日通过率趋势。
            </p>
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <select
              aria-label="统计天数"
              className="h-9 rounded-lg border border-border-default bg-canvas px-3 text-sm"
              value={days}
              onChange={(e) => onDaysChange(Number(e.target.value))}
            >
              <option value={7}>最近 7 天</option>
              <option value={30}>最近 30 天</option>
              <option value={90}>最近 90 天</option>
            </select>
            <select
              aria-label="按评测集筛选"
              className="h-9 rounded-lg border border-border-default bg-canvas px-3 text-sm"
              value={datasetId}
              onChange={(e) => onDatasetIdChange(e.target.value)}
            >
              <option value="">全部评测集</option>
              {datasets.map((ds) => (
                <option key={ds.id} value={ds.id}>
                  {ds.name}
                </option>
              ))}
            </select>
          </div>
        </div>

        {reportQuery.isLoading ? (
          <p className={PAGE_LOADING_CLASS}>加载成本报表中…</p>
        ) : reportQuery.isError ? (
          <InlineAlert variant="danger">
            {adminErrorMessage(reportQuery.error)}
          </InlineAlert>
        ) : report ? (
          <div className="space-y-6">
            <div className="grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
              <div className={ADMIN_CARD_CLASS}>
                <p className={ADMIN_MUTED_CLASS}>实验运行次数</p>
                <p className="mt-1 text-xl font-semibold text-text-primary">
                  {report.run_count}
                </p>
              </div>
              <div className={ADMIN_CARD_CLASS}>
                <p className={ADMIN_MUTED_CLASS}>Trial 总数</p>
                <p className="mt-1 text-xl font-semibold text-text-primary">
                  {report.trial_count}
                </p>
              </div>
              <div className={ADMIN_CARD_CLASS}>
                <p className={ADMIN_MUTED_CLASS}>累计 Tokens</p>
                <p className="mt-1 text-xl font-semibold text-text-primary">
                  {report.total_tokens.toLocaleString()}
                </p>
              </div>
              <div className={ADMIN_CARD_CLASS}>
                <p className={ADMIN_MUTED_CLASS}>累计估算成本</p>
                <p className="mt-1 text-xl font-semibold text-text-primary">
                  {formatUsd(report.total_cost_usd)}
                </p>
              </div>
            </div>

            <div>
              <h3 className="mb-2 text-xs font-semibold uppercase tracking-wide text-text-muted">
                每日趋势
              </h3>
              {report.daily.length === 0 ? (
                <p className={ADMIN_MUTED_CLASS}>当前时间窗口内暂无评测运行数据。</p>
              ) : (
                <div className="overflow-x-auto rounded-lg border border-border-default">
                  <table className="w-full text-left text-xs">
                    <thead className="bg-surface-muted text-text-muted">
                      <tr>
                        <th className="px-3 py-2">日期</th>
                        <th className="px-3 py-2">实验数</th>
                        <th className="px-3 py-2">Trial 数</th>
                        <th className="px-3 py-2">Tokens</th>
                        <th className="px-3 py-2">成本</th>
                        <th className="px-3 py-2">通过率</th>
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-border-default">
                      {report.daily.map((d) => (
                        <tr key={d.date}>
                          <td className="px-3 py-2 font-mono">{d.date}</td>
                          <td className="px-3 py-2">{d.run_count}</td>
                          <td className="px-3 py-2">{d.trial_count}</td>
                          <td className="px-3 py-2">
                            {(d.input_tokens + d.output_tokens).toLocaleString()}
                          </td>
                          <td className="px-3 py-2">{formatUsd(d.total_cost_usd)}</td>
                          <td className="px-3 py-2">{formatPercent(d.pass_rate)}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
            </div>

            <div>
              <h3 className="mb-2 text-xs font-semibold uppercase tracking-wide text-text-muted">
                按评测集分布
              </h3>
              {report.by_dataset.length === 0 ? (
                <p className={ADMIN_MUTED_CLASS}>暂无按评测集统计数据。</p>
              ) : (
                <div className="overflow-x-auto rounded-lg border border-border-default">
                  <table className="w-full text-left text-xs">
                    <thead className="bg-surface-muted text-text-muted">
                      <tr>
                        <th className="px-3 py-2">评测集</th>
                        <th className="px-3 py-2">实验数</th>
                        <th className="px-3 py-2">Trial 数</th>
                        <th className="px-3 py-2">Tokens</th>
                        <th className="px-3 py-2">成本</th>
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-border-default">
                      {report.by_dataset.map((row) => (
                        <tr key={row.dataset_id}>
                          <td className="px-3 py-2 font-medium">{row.dataset_name}</td>
                          <td className="px-3 py-2">{row.run_count}</td>
                          <td className="px-3 py-2">{row.trial_count}</td>
                          <td className="px-3 py-2">
                            {(row.input_tokens + row.output_tokens).toLocaleString()}
                          </td>
                          <td className="px-3 py-2">{formatUsd(row.total_cost_usd)}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
            </div>
          </div>
        ) : null}
      </section>
    </div>
  );
}
