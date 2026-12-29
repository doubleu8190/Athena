import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import {
  CheckCircle2,
  Database,
  FlaskConical,
  GitCompareArrows,
  History,
  Play,
  Plus,
  Trash2,
  UploadCloud,
  XCircle,
} from "lucide-react";
import { useId, useState } from "react";

import { formatDateTime } from "../../shared/lib/format";
import {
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
  Select,
  SelectContent,
  SelectItem,
  SelectSeparator,
  SelectTrigger,
  SelectValue,
  Tabs,
  TabsContent,
  TabsList,
  TabsTrigger,
  Textarea,
  cn,
} from "../../shared/ui";
import { adminErrorMessage } from "../admin/errorMessages";
import { AdminPagination } from "../admin/AdminPagination";
import {
  compareEvalRuns,
  downloadEvalRunJunit,
  downloadEvalRunMarkdown,
  listEvalRuns,
  setEvalBaseline,
} from "./api";
import {
  useCancelEvalRunMutation,
  useCreateEvalCaseMutation,
  useCreateEvalDatasetMutation,
  useCreateEvalRunMutation,
  useDeleteEvalCaseMutation,
  useDeleteEvalDatasetMutation,
  useEvalCases,
  useEvalDatasets,
  useEvalRuns,
  useEvalTrialDetail,
  useEvalTrials,
  useImportEvalSessionCaseMutation,
  usePreviewEvalSessionImportMutation,
  usePublishEvalDatasetMutation,
  useSubmitEvalHumanReviewMutation,
} from "./hooks";
import { CheckpointImportDrawer } from "./CheckpointImportDrawer";
import { ExperimentsPanel } from "./ExperimentsPanel";
import { TrajectoryAssertionEditor } from "./TrajectoryAssertionEditor";
import {
  evalRunStatusBadge,
  evalTrialStatusBadge,
  formatPercent,
  type EvalCaseGraderDef,
  type EvalCaseSeverity,
  type EvalDataset,
  type EvalRun,
  type EvalTrial,
} from "./model";

type EvalsTab = "datasets" | "experiments" | "runs";

const EVAL_DATASET_SLUG_PATTERN = /^[a-z0-9][a-z0-9_-]{1,126}$/;
const EVAL_DATASET_SLUG_RULE =
  "Slug 需为 2-127 位小写字母、数字、下划线或连字符，且以字母或数字开头。";
const EVAL_DATASET_NAME_RULE = "评测集名称不能为空且不能超过 200 个字符。";

export function AdminEvalsPage() {
  const [activeTab, setActiveTab] = useState<EvalsTab>("datasets");
  const [runsPage, setRunsPage] = useState(1);
  const [selectedDatasetId, setSelectedDatasetId] = useState<string | null>(null);
  const [selectedRunId, setSelectedRunId] = useState<string | null>(null);
  const [selectedTrialId, setSelectedTrialId] = useState<string | null>(null);

  const [createDatasetOpen, setCreateDatasetOpen] = useState(false);
  const [createCaseOpen, setCreateCaseOpen] = useState(false);
  const [createRunOpen, setCreateRunOpen] = useState(false);
  const [importCkptOpen, setImportCkptOpen] = useState(false);
  const [importSessionOpen, setImportSessionOpen] = useState(false);

  const datasetsQuery = useEvalDatasets(1);
  const datasets = datasetsQuery.data?.items ?? [];
  const activeDataset: EvalDataset | null =
    datasets.find((d) => d.id === selectedDatasetId) ?? datasets[0] ?? null;

  const casesQuery = useEvalCases(
    activeDataset?.id ?? null,
    activeTab === "datasets",
  );
  const runsQuery = useEvalRuns(
    undefined,
    runsPage,
    20,
    activeTab === "runs",
  );
  const runs = runsQuery.data?.items ?? [];
  const runsTotal = runsQuery.data?.total ?? 0;
  const activeRun: EvalRun | null =
    runs.find((r) => r.id === selectedRunId) ?? runs[0] ?? null;
  const trialsQuery = useEvalTrials(
    activeRun?.id ?? null,
    activeTab === "runs",
  );
  const trialDetailQuery = useEvalTrialDetail(
    selectedTrialId,
    activeTab === "runs",
  );

  const deleteDatasetMutation = useDeleteEvalDatasetMutation();
  const publishDatasetMutation = usePublishEvalDatasetMutation();
  const deleteCaseMutation = useDeleteEvalCaseMutation();
  const cancelRunMutation = useCancelEvalRunMutation();

  return (
    <div className={PAGE_SHELL_CLASS}>
      <header className={PAGE_HEADING_CLASS}>
        <div className={PAGE_HEADING_COPY_CLASS}>
          <h1 className={PAGE_TITLE_CLASS}>评测系统</h1>
          <p className={PAGE_DESC_CLASS}>
            管理端到端 Agent 评测集版本快照，发起多轮回归实验并查看规则与 LLM Judge 评分报告。
          </p>
        </div>
        <div className="flex shrink-0 flex-wrap items-center gap-2">
          <Button
            type="button"
            variant="secondary"
            onClick={() => setImportCkptOpen(true)}
          >
            <History
              aria-hidden="true"
              focusable="false"
              size={15}
              strokeWidth={1.7}
            />
            导入 Checkpoint 样本
          </Button>
          <Button
            type="button"
            variant="primary"
            onClick={() => setCreateRunOpen(true)}
            disabled={datasets.length === 0}
          >
            <Play
              aria-hidden="true"
              focusable="false"
              size={15}
              strokeWidth={1.7}
            />
            发起评测
          </Button>
        </div>
      </header>

      <Tabs
        onValueChange={(value) => setActiveTab(value as EvalsTab)}
        value={activeTab}
        variant="underline"
      >
        <TabsList aria-label="评测系统视图" className="w-full">
          <TabsTrigger value="datasets">
            <Database
              aria-hidden="true"
              focusable="false"
              size={15}
              strokeWidth={1.7}
            />
            评测集与用例
          </TabsTrigger>
          <TabsTrigger value="experiments">
            <GitCompareArrows
              aria-hidden="true"
              focusable="false"
              size={15}
              strokeWidth={1.7}
            />
            A/B 实验台
          </TabsTrigger>
          <TabsTrigger value="runs">
            <FlaskConical
              aria-hidden="true"
              focusable="false"
              size={15}
              strokeWidth={1.7}
            />
            实验运行与报告
          </TabsTrigger>
        </TabsList>

        <TabsContent className="mt-5" value="datasets">
          <div className="grid gap-6 lg:grid-cols-[320px_1fr]">
            {/* 左侧评测集列表 */}
            <section className={ADMIN_SECTION_CLASS}>
              <header className={ADMIN_SECTION_HEADING_CLASS}>
                <div className="flex flex-wrap items-center gap-2">
                  <h2>评测集</h2>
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
              </header>

              {datasetsQuery.isLoading ? (
                <p className={PAGE_LOADING_CLASS}>加载评测集中…</p>
              ) : datasets.length === 0 ? (
                <EmptyState
                  action={
                    <Button
                      onClick={() => setCreateDatasetOpen(true)}
                      size="sm"
                      type="button"
                      variant="primary"
                    >
                      <Plus className="h-3.5 w-3.5" aria-hidden="true" />
                      新建评测集
                    </Button>
                  }
                  className="border-0 bg-transparent"
                  compact
                  description="创建一个评测集并添加端到端对话用例。"
                  icon="book"
                  title="暂无评测集"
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
                  <header className={ADMIN_SECTION_HEADING_CLASS}>
                    <div>
                      <h2>{activeDataset.name} — 用例草稿</h2>
                      <p className={cn(ADMIN_MUTED_CLASS, "mt-1")}>
                        {activeDataset.description || "无描述"} · 当前发布版本 v
                        {activeDataset.latest_version_no}
                      </p>
                    </div>
                    <div className="flex shrink-0 flex-wrap items-center gap-2">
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
                        导入会话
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
                  </header>

                  {publishDatasetMutation.isError ? (
                    <InlineAlert variant="danger">
                      {adminErrorMessage(publishDatasetMutation.error)}
                    </InlineAlert>
                  ) : null}

                  {casesQuery.isLoading ? (
                    <p className={PAGE_LOADING_CLASS}>加载用例中…</p>
                  ) : (casesQuery.data?.items ?? []).length === 0 ? (
                    <EmptyState
                      className="border-0 bg-transparent"
                      compact
                      description="点击右上角「添加用例」录入单轮或多轮对话及评分标准。"
                      icon="book"
                      title="暂无测试用例"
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
                  className="border-0 bg-transparent"
                  compact
                  description="左侧选择评测集后即可管理其测试用例与版本快照。"
                  icon="book"
                  title="请选择或创建一个评测集"
                />
              )}
            </section>
          </div>
        </TabsContent>

        <TabsContent className="mt-5" value="experiments">
          <ExperimentsPanel />
        </TabsContent>

        <TabsContent className="mt-5" value="runs">
          <div className="space-y-6">
            {/* 实验 Run 列表 */}
            <section className={ADMIN_SECTION_CLASS}>
              <header className={ADMIN_SECTION_HEADING_CLASS}>
                <div>
                  <h2>实验运行记录</h2>
                </div>
                <span className={ADMIN_DATA_COUNT_CLASS}>共 {runsTotal} 次</span>
              </header>

              {runsQuery.isLoading ? (
                <p className={PAGE_LOADING_CLASS}>加载实验记录中…</p>
              ) : runs.length === 0 ? (
                <EmptyState
                  action={
                    <Button
                      disabled={datasets.length === 0}
                      onClick={() => setCreateRunOpen(true)}
                      size="sm"
                      type="button"
                      variant="primary"
                    >
                      <Play className="h-3.5 w-3.5" aria-hidden="true" />
                      发起评测
                    </Button>
                  }
                  className="border-0 bg-transparent"
                  compact
                  description="点击「发起评测」启动第一次端到端回归。"
                  icon="spark"
                  title="暂无评测运行记录"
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
                            {run.baseline && <Badge variant="neutral">推荐基线</Badge>}
                          </div>
                          {run.status === "queued" || run.status === "running" ? (
                            <div className="flex shrink-0 flex-wrap items-center gap-2">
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
                            </div>
                          ) : null}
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
                            <span className={ADMIN_MUTED_CLASS}>创建时间: </span>
                            <span>{formatDateTime(run.created_at)}</span>
                          </div>
                        </div>
                      </li>
                    );
                  })}
                </ul>
              )}
              {runsTotal > 0 ? (
                <AdminPagination
                  label="实验运行分页"
                  onPageChange={(nextPage) => {
                    setRunsPage(nextPage);
                    setSelectedRunId(null);
                    setSelectedTrialId(null);
                  }}
                  page={runsPage}
                  pageSize={runsQuery.data?.page_size ?? 20}
                  total={runsTotal}
                />
              ) : null}
            </section>

            {activeRun?.status === "completed" && (
              <RunComparisonPanel key={activeRun.id} run={activeRun} runs={runs} />
            )}

            {/* Trial 列表与详情 */}
            {activeRun ? (
              <div className="grid gap-6 lg:grid-cols-[1fr_1fr]">
                <section className={ADMIN_SECTION_CLASS}>
                  <header className={ADMIN_SECTION_HEADING_CLASS}>
                    <div className="flex flex-wrap items-center gap-2">
                      <h2>Trial 明细（{activeRun.name}）</h2>
                      <RunReportButtons run={activeRun} />
                    </div>
                  </header>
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
                            </div>
                            {(() => {
                              const badge = evalTrialStatusBadge(t.status, t.final_passed);
                              return <Badge variant={badge.variant}>{badge.label}</Badge>;
                            })()}
                          </div>
                          <p className="mt-1 text-xs text-text-muted">
                            得分: {t.auto_score ?? "—"} · 执行耗时: {t.latency_ms ?? 0} ms
                            {t.grading_latency_ms != null
                              ? ` · 评判耗时: ${t.grading_latency_ms} ms`
                              : ""}{" "}
                            · Tokens: {t.input_tokens + t.output_tokens}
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
                  <header className={ADMIN_SECTION_HEADING_CLASS}>
                    <div>
                      <h2>轨迹与评分详情</h2>
                    </div>
                  </header>
                  {!selectedTrialId ? (
                    <EmptyState
                      className="border-0 bg-transparent"
                      compact
                      description="点击左侧任意 Trial 查看对话记录、工具轨迹与 Grader 得分明细。"
                      icon="book"
                      title="选择一个 Trial"
                    />
                  ) : trialDetailQuery.isLoading ? (
                    <p className={PAGE_LOADING_CLASS}>加载详情中…</p>
                  ) : trialDetailQuery.data ? (
                    <div className="space-y-4">
                      <HumanReviewForm
                        key={trialDetailQuery.data.trial.id}
                        trial={trialDetailQuery.data.trial}
                      />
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
                                {tc.function_name || tc.tool_id}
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
        </TabsContent>
      </Tabs>

      <CreateDatasetDialog
        open={createDatasetOpen}
        onOpenChange={setCreateDatasetOpen}
        onCreated={(ds) => setSelectedDatasetId(ds.id)}
      />

      {activeDataset ? (
        <CreateCaseDialog
          datasetId={activeDataset.id}
          open={createCaseOpen}
          onOpenChange={setCreateCaseOpen}
        />
      ) : null}

      <CheckpointImportDrawer
        datasetId={activeDataset?.id}
        onOpenChange={setImportCkptOpen}
        open={importCkptOpen}
      />

      {activeDataset ? (
        <ImportSessionDialog
          datasetId={activeDataset.id}
          open={importSessionOpen}
          onOpenChange={setImportSessionOpen}
        />
      ) : null}

      <CreateRunDialog
        datasets={datasets}
        defaultDatasetId={activeDataset?.id}
        open={createRunOpen}
        onOpenChange={setCreateRunOpen}
        onCreated={(run) => {
          setRunsPage(1);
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
  const [formError, setFormError] = useState<string | null>(null);
  const mutation = useCreateEvalDatasetMutation();

  function handleOpenChange(nextOpen: boolean) {
    if (!nextOpen) {
      setFormError(null);
      mutation.reset();
    }
    onOpenChange(nextOpen);
  }

  function handleSubmit(e: React.FormEvent) {
    e.preventDefault();
    const normalizedSlug = slug.trim().toLowerCase();
    const trimmedName = name.trim();
    if (!EVAL_DATASET_SLUG_PATTERN.test(normalizedSlug)) {
      setFormError(EVAL_DATASET_SLUG_RULE);
      return;
    }
    if (trimmedName.length === 0 || trimmedName.length > 200) {
      setFormError(EVAL_DATASET_NAME_RULE);
      return;
    }
    setFormError(null);
    mutation.mutate(
      {
        slug: normalizedSlug,
        name: trimmedName,
        description: description.trim() || undefined,
      },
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
    <Dialog open={open} onOpenChange={handleOpenChange}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>新建评测集</DialogTitle>
          <DialogDescription>创建用于组织测试用例和版本快照的评测集。</DialogDescription>
        </DialogHeader>
        <form onSubmit={handleSubmit}>
          <DialogBody className="space-y-3">
            {formError ? (
              <InlineAlert variant="danger">{formError}</InlineAlert>
            ) : mutation.isError ? (
              <InlineAlert variant="danger">{adminErrorMessage(mutation.error)}</InlineAlert>
            ) : null}
            <div>
              <label className="mb-1 block text-xs font-medium">Slug（唯一英文标识）</label>
              <Input
                required
                placeholder="例如: athena-agent-smoke"
                value={slug}
                onChange={(e) => {
                  setSlug(e.target.value);
                  setFormError(null);
                  mutation.reset();
                }}
              />
              <p className="mt-1 text-xs text-text-muted">{EVAL_DATASET_SLUG_RULE}</p>
            </div>
            <div>
              <label className="mb-1 block text-xs font-medium">名称</label>
              <Input
                required
                placeholder="例如: Athena 核心回归集"
                value={name}
                onChange={(e) => {
                  setName(e.target.value);
                  setFormError(null);
                  mutation.reset();
                }}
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
            <Button type="button" variant="secondary" onClick={() => handleOpenChange(false)}>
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
  const severitySelectId = useId();
  const [caseKey, setCaseKey] = useState("");
  const [title, setTitle] = useState("");
  const [severity, setSeverity] = useState<EvalCaseSeverity>("normal");
  const [promptText, setPromptText] = useState("");
  const [keywords, setKeywords] = useState("");
  const [judgeRubric, setJudgeRubric] = useState("");
  const [trajectoryGraders, setTrajectoryGraders] = useState<EvalCaseGraderDef[]>([]);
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
        include_trajectory: trajectoryGraders.length > 0,
      });
    }
    graders.push(...trajectoryGraders);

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
          setTrajectoryGraders([]);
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
                <label
                  className="mb-1 block text-xs font-medium"
                  htmlFor={severitySelectId}
                >
                  严重度
                </label>
                <Select
                  onValueChange={(value) =>
                    setSeverity(value as EvalCaseSeverity)
                  }
                  value={severity}
                >
                  <SelectTrigger id={severitySelectId}>
                    <SelectValue />
                  </SelectTrigger>
                  <SelectContent>
                    <SelectItem value="normal">normal</SelectItem>
                    <SelectItem value="critical">critical</SelectItem>
                    <SelectItem value="smoke">smoke</SelectItem>
                  </SelectContent>
                </Select>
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
            <TrajectoryAssertionEditor
              onChange={setTrajectoryGraders}
              value={trajectoryGraders}
            />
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

const DEFAULT_TOOL_EXECUTION_MODE = "__default__";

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
  const datasetSelectId = useId();
  const toolExecutionModeSelectId = useId();
  const [datasetId, setDatasetId] = useState(defaultDatasetId ?? datasets[0]?.id ?? "");
  const [name, setName] = useState("");
  const [trialsPerCase, setTrialsPerCase] = useState(1);
  const [modelProfileId, setModelProfileId] = useState("");
  const [toolExecutionMode, setToolExecutionMode] = useState("");
  const [executionOverrides, setExecutionOverrides] = useState("");
  const [budgetConfig, setBudgetConfig] = useState("");
  const [configError, setConfigError] = useState("");
  const mutation = useCreateEvalRunMutation();

  const effectiveDatasetId = datasetId || defaultDatasetId || datasets[0]?.id || "";

  function handleSubmit(e: React.FormEvent) {
    e.preventDefault();
    if (!effectiveDatasetId) {
      return;
    }
    let target: Record<string, unknown>;
    let budget: Record<string, unknown>;
    try {
      target = parseEvalConfig(executionOverrides);
      budget = parseEvalConfig(budgetConfig);
      setConfigError("");
    } catch {
      setConfigError("配置覆写和预算必须是 JSON 对象。");
      return;
    }
    const mergedOverrides: Record<string, unknown> = { ...target };
    if (modelProfileId.trim()) {
      mergedOverrides.model_profile_id = modelProfileId.trim();
    }
    if (toolExecutionMode) {
      mergedOverrides.tool_execution_mode = toolExecutionMode;
    }
    mutation.mutate(
      {
        dataset_id: effectiveDatasetId,
        name: name.trim() || undefined,
        trials_per_case: trialsPerCase,
        execution_overrides: mergedOverrides,
        budget_config: budget,
      },
      {
        onSuccess: (created) => {
          setName("");
          setModelProfileId("");
          setToolExecutionMode("");
          setExecutionOverrides("");
          setBudgetConfig("");
          setConfigError("");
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
              <label
                className="mb-1 block text-xs font-medium"
                htmlFor={datasetSelectId}
              >
                评测集
              </label>
              <Select
                onValueChange={setDatasetId}
                value={effectiveDatasetId || undefined}
              >
                <SelectTrigger id={datasetSelectId}>
                  <SelectValue placeholder="选择评测集" />
                </SelectTrigger>
                <SelectContent>
                  {datasets.map((ds) => (
                    <SelectItem key={ds.id} value={ds.id}>
                      {ds.name} (v{ds.latest_version_no})
                    </SelectItem>
                  ))}
                </SelectContent>
              </Select>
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
            <div>
              <label
                className="mb-1 block text-xs font-medium"
                htmlFor={toolExecutionModeSelectId}
              >
                外部 MCP 工具执行模式
              </label>
              <Select
                onValueChange={(value) =>
                  setToolExecutionMode(
                    value === DEFAULT_TOOL_EXECUTION_MODE ? "" : value,
                  )
                }
                value={toolExecutionMode || DEFAULT_TOOL_EXECUTION_MODE}
              >
                <SelectTrigger id={toolExecutionModeSelectId}>
                  <SelectValue />
                </SelectTrigger>
                <SelectContent>
                  <SelectItem value={DEFAULT_TOOL_EXECUTION_MODE}>
                    默认服务配置（推荐 MOCK_EXTERNAL）
                  </SelectItem>
                  <SelectItem value="MOCK_EXTERNAL">
                    MOCK_EXTERNAL（外部 MCP 必须命中 Mock）
                  </SelectItem>
                  <SelectItem value="READ_ONLY_LIVE">
                    READ_ONLY_LIVE（仅只读 MCP 实跑，写操作/未标注拦截）
                  </SelectItem>
                  <SelectItem value="LIVE_WITH_MOCK">
                    LIVE_WITH_MOCK（未命中 Mock 时穿透实跑，仅 Staging 联调）
                  </SelectItem>
                </SelectContent>
              </Select>
            </div>
            <details className="space-y-2">
              <summary className="cursor-pointer text-sm">配置覆写与预算</summary>
              <label className="block text-xs font-medium">
                执行覆写（JSON）
                <Textarea
                  rows={3}
                  value={executionOverrides}
                  placeholder={'{"temperature": 0, "top_k": 5}'}
                  onChange={(event) => setExecutionOverrides(event.target.value)}
                />
              </label>
              <label className="block text-xs font-medium">
                预算（JSON）
                <Textarea
                  rows={3}
                  value={budgetConfig}
                  placeholder={'{"max_tokens": 20000, "trial_timeout_seconds": 120, "grading_timeout_seconds": 120}'}
                  onChange={(event) => setBudgetConfig(event.target.value)}
                />
              </label>
            </details>
            {configError && <InlineAlert variant="danger">{configError}</InlineAlert>}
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

function parseEvalConfig(text: string): Record<string, unknown> {
  const value: unknown = text.trim() ? JSON.parse(text) : {};
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    throw new Error("Invalid eval configuration");
  }
  return value as Record<string, unknown>;
}

const comparisonLabels = {
  ADDED: "新增用例",
  REMOVED: "移除用例",
  REGRESSED: "通过率下降",
  IMPROVED: "通过率上升",
  PASSING: "全部通过",
  FAILING: "通过率未变",
};

const NO_COMPARISON_BASELINE = "none";

function RunComparisonPanel({ run, runs }: { run: EvalRun; runs: EvalRun[] }) {
  const baselineSelectId = useId();
  const [selectedBaseline, setSelectedBaseline] = useState<string>();
  const [regressionsOnly, setRegressionsOnly] = useState(false);
  const queryClient = useQueryClient();
  const datasetRunsQuery = useQuery({
    queryKey: ["admin", "evals", "runs", run.dataset_id, "candidates"],
    queryFn: () => listEvalRuns(run.dataset_id, 1, 100),
  });
  const recommendedBaseline = datasetRunsQuery.data?.recommended_baseline ?? null;
  const candidatePool = datasetRunsQuery.data?.items ?? runs;
  const mergedPool =
    recommendedBaseline && !candidatePool.some((item) => item.id === recommendedBaseline.id)
      ? [recommendedBaseline, ...candidatePool]
      : candidatePool;
  const candidates = mergedPool.filter(
    (candidate) =>
      candidate.id !== run.id &&
      candidate.dataset_id === run.dataset_id &&
      candidate.status === "completed",
  );
  const defaultRecommendedId =
    recommendedBaseline &&
    recommendedBaseline.id !== run.id &&
    recommendedBaseline.dataset_id === run.dataset_id &&
    recommendedBaseline.status === "completed"
      ? recommendedBaseline.id
      : candidates.find((candidate) => candidate.baseline)?.id;
  const baseline =
    selectedBaseline ??
    run.baseline_run_id ??
    defaultRecommendedId ??
    "";
  const canSelectBaseline = Boolean(baseline) || candidates.length > 0;
  const baselinePlaceholder = datasetRunsQuery.isPending
    ? "正在加载实验…"
    : datasetRunsQuery.isError
      ? "实验加载失败"
      : "暂无可对比实验";
  const baselineMutation = useMutation({
    mutationFn: () => setEvalBaseline(run.id, !run.baseline),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: ["admin", "evals", "runs"] }),
  });
  const comparison = useQuery({
    queryKey: ["admin", "evals", "diff", run.id, baseline],
    queryFn: () => compareEvalRuns(run.id, baseline),
    enabled: Boolean(baseline),
  });
  const cases = comparison.data?.cases.filter(
    (item) => !regressionsOnly || item.change === "REGRESSED",
  );
  return (
    <section className={ADMIN_SECTION_CLASS}>
      <header className={ADMIN_SECTION_HEADING_CLASS}>
        <div>
          <h2>逐条回归对比</h2>
        </div>
        <Button
          type="button"
          size="sm"
          variant="secondary"
          disabled={baselineMutation.isPending}
          onClick={() => baselineMutation.mutate()}
        >
          {run.baseline ? "取消推荐基线" : "设为推荐基线"}
        </Button>
      </header>
      {baselineMutation.isError ? (
        <InlineAlert variant="danger">{adminErrorMessage(baselineMutation.error)}</InlineAlert>
      ) : null}
      <div className="flex flex-wrap items-center gap-x-5 gap-y-3">
        <div className="flex w-full min-w-0 flex-wrap items-center gap-x-3 gap-y-2 sm:w-auto">
          <label htmlFor={baselineSelectId} className="shrink-0 text-sm font-medium">
            对比基线
          </label>
          <Select
            disabled={!canSelectBaseline}
            value={baseline}
            onValueChange={(value) =>
              setSelectedBaseline(value === NO_COMPARISON_BASELINE ? "" : value)
            }
          >
            <SelectTrigger id={baselineSelectId} className="w-full min-w-0 sm:w-64">
              <SelectValue placeholder={canSelectBaseline ? "选择实验" : baselinePlaceholder} />
            </SelectTrigger>
            <SelectContent align="start" aria-label="基线实验">
              {baseline && (
                <>
                  <SelectItem value={NO_COMPARISON_BASELINE}>不对比</SelectItem>
                  <SelectSeparator />
                </>
              )}
              {baseline && !candidates.some((candidate) => candidate.id === baseline) && (
                <SelectItem value={baseline}>{baseline}</SelectItem>
              )}
              {candidates.map((candidate) => (
                <SelectItem
                  key={candidate.id}
                  value={candidate.id}
                  title={candidate.name}
                  className="[&>span:first-child]:truncate"
                >
                  {candidate.name}
                </SelectItem>
              ))}
            </SelectContent>
          </Select>
        </div>
        <label className="inline-flex items-center gap-2 text-sm">
          <input
            type="checkbox"
            checked={regressionsOnly}
            onChange={(event) => setRegressionsOnly(event.target.checked)}
          />
          只看回归
        </label>
      </div>
      {comparison.isFetching && (
        <p className="mt-4 text-xs text-text-secondary">加载对比结果中…</p>
      )}
      {comparison.isError ? (
        <div className="mt-4">
          <InlineAlert variant="danger">{adminErrorMessage(comparison.error)}</InlineAlert>
        </div>
      ) : null}
      {cases?.length === 0 && (
        <p className="mt-4 text-xs text-text-secondary">没有符合筛选的用例</p>
      )}
      {cases && cases.length > 0 && (
        <div className="mt-4 overflow-x-auto rounded-xl border border-border-subtle">
          <table className="w-full text-left text-sm">
            <thead className="bg-subtle text-xs text-text-secondary">
              <tr>
                <th className="px-3 py-2 font-medium">用例</th>
                <th className="px-3 py-2 font-medium">变化</th>
                <th className="px-3 py-2 font-medium">通过率</th>
                <th className="px-3 py-2 font-medium">平均分</th>
                <th className="px-3 py-2 font-medium">平均延迟（ms）</th>
                <th className="px-3 py-2 font-medium">平均 Token</th>
              </tr>
            </thead>
            <tbody>
              {cases.map(({ case_id, change, baseline: before, current: after }) => (
                <tr className="border-t border-border-subtle" key={case_id}>
                  <th className="px-3 py-2 font-medium text-text-primary" scope="row">
                    {(after ?? before)?.title}
                  </th>
                  <td className="px-3 py-2">{comparisonLabels[change]}</td>
                  <td className="px-3 py-2">
                    {before ? formatPercent(before.pass_rate) : "—"} →{" "}
                    {after ? formatPercent(after.pass_rate) : "—"}
                  </td>
                  <td className="px-3 py-2">
                    {before?.mean_score ?? "—"} → {after?.mean_score ?? "—"}
                  </td>
                  <td className="px-3 py-2">
                    {before?.mean_latency_ms ?? "—"} → {after?.mean_latency_ms ?? "—"}
                  </td>
                  <td className="px-3 py-2">
                    {before?.mean_tokens ?? "—"} → {after?.mean_tokens ?? "—"}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}


function triggerBlobDownload(file: { blob: Blob; filename: string }, fallbackName: string) {
  const url = URL.createObjectURL(file.blob);
  const anchor = document.createElement("a");
  anchor.href = url;
  anchor.download = file.filename !== "download" ? file.filename : fallbackName;
  document.body.appendChild(anchor);
  anchor.click();
  anchor.remove();
  URL.revokeObjectURL(url);
}

function RunReportButtons({ run }: { run: EvalRun }) {
  const markdownMutation = useMutation({
    mutationFn: () => downloadEvalRunMarkdown(run.id),
    onSuccess: (file) => triggerBlobDownload(file, `${run.name || run.id}.md`),
  });
  const junitMutation = useMutation({
    mutationFn: () => downloadEvalRunJunit(run.id),
    onSuccess: (file) => triggerBlobDownload(file, `${run.name || run.id}.xml`),
  });
  const failed = markdownMutation.isError || junitMutation.isError;
  return (
    <div className="flex flex-wrap items-center gap-1.5">
      <Button
        type="button"
        size="sm"
        variant="ghost"
        disabled={markdownMutation.isPending}
        onClick={() => markdownMutation.mutate()}
      >
        导出 Markdown
      </Button>
      <Button
        type="button"
        size="sm"
        variant="ghost"
        disabled={junitMutation.isPending}
        onClick={() => junitMutation.mutate()}
      >
        导出 JUnit XML
      </Button>
      {failed ? <span className="text-xs text-rose-600">导出失败，请稍后重试。</span> : null}
    </div>
  );
}

function HumanReviewForm({ trial }: { trial: EvalTrial }) {
  const [score, setScore] = useState("");
  const [reasoning, setReasoning] = useState("");
  const [scoreError, setScoreError] = useState<string | null>(null);
  const mutation = useSubmitEvalHumanReviewMutation();
  const terminal = ["completed", "failed", "timeout", "cancelled"].includes(
    trial.status,
  );

  function submit(passed: boolean) {
    const trimmed = score.trim();
    if (trimmed) {
      const parsed = Number(trimmed);
      if (!Number.isFinite(parsed) || parsed < 0 || parsed > 1) {
        setScoreError("分数须为 0 到 1 之间的数字。");
        return;
      }
    }
    setScoreError(null);
    mutation.mutate({
      trialId: trial.id,
      input: {
        passed,
        score: trimmed ? Number(trimmed) : undefined,
        reasoning: reasoning.trim() || undefined,
      },
    });
  }

  return (
    <div className={ADMIN_CARD_CLASS}>
      <h3 className="text-xs font-semibold uppercase tracking-wide text-text-muted">
        人工复核
      </h3>
      <p className="mt-1 text-xs text-text-secondary">
        {trial.human_override_passed == null
          ? "尚未人工复核"
          : `已复核：${trial.human_override_passed ? "通过" : "不通过"}${
              trial.human_override_score != null
                ? `（${trial.human_override_score}）`
                : ""
            }`}
      </p>
      <div className="mt-2 grid gap-2 sm:grid-cols-[130px_1fr]">
        <Input
          aria-label="人工复核分数"
          inputMode="decimal"
          placeholder="分数 0-1（可选）"
          value={score}
          onChange={(e) => {
            setScore(e.target.value);
            if (scoreError) {
              setScoreError(null);
            }
          }}
          disabled={!terminal || mutation.isPending}
        />
        <Input
          aria-label="人工复核理由"
          placeholder="复核理由（可选）"
          value={reasoning}
          onChange={(e) => setReasoning(e.target.value)}
          disabled={!terminal || mutation.isPending}
        />
      </div>
      {scoreError ? (
        <p className="mt-2 text-xs text-rose-600" role="alert">
          {scoreError}
        </p>
      ) : null}
      <div className="mt-2 flex flex-wrap items-center gap-2">
        <Button
          type="button"
          size="sm"
          variant="secondary"
          disabled={!terminal || mutation.isPending}
          onClick={() => submit(true)}
        >
          复核通过
        </Button>
        <Button
          type="button"
          size="sm"
          variant="ghost"
          disabled={!terminal || mutation.isPending}
          onClick={() => submit(false)}
        >
          复核不通过
        </Button>
        {mutation.isError ? (
          <span className="text-xs text-rose-600">
            {adminErrorMessage(mutation.error)}
          </span>
        ) : null}
      </div>
    </div>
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
  const [formError, setFormError] = useState<string | null>(null);
  const previewMutation = usePreviewEvalSessionImportMutation();
  const importMutation = useImportEvalSessionCaseMutation();
  const preview = previewMutation.data ?? null;

  function reset() {
    setSessionId("");
    setFormError(null);
    previewMutation.reset();
    importMutation.reset();
  }

  function handleOpenChange(nextOpen: boolean) {
    if (!nextOpen) {
      reset();
    }
    onOpenChange(nextOpen);
  }

  function handlePreview(e: React.FormEvent) {
    e.preventDefault();
    if (!sessionId.trim()) {
      setFormError("请输入线上会话 ID。");
      return;
    }
    setFormError(null);
    importMutation.reset();
    previewMutation.mutate(sessionId.trim());
  }

  function handleImport() {
    if (!preview) {
      return;
    }
    importMutation.mutate(
      {
        datasetId,
        input: {
          session_id: preview.session_id,
          case_key: preview.suggested_case_key,
          title: preview.suggested_title,
          apply_redaction: true,
        },
      },
      {
        onSuccess: () => handleOpenChange(false),
      },
    );
  }

  return (
    <Dialog open={open} onOpenChange={handleOpenChange}>
      <DialogContent className="max-w-lg">
        <DialogHeader>
          <DialogTitle>从线上会话导入用例</DialogTitle>
          <DialogDescription>
            按会话 ID 预览脱敏后的对话轮次、工具 Mock 与建议评分器，再导入为当前评测集的草稿用例。
          </DialogDescription>
        </DialogHeader>
        <DialogBody className="space-y-3">
          <form className="flex items-end gap-2" onSubmit={handlePreview}>
            <div className="flex-1">
              <label
                className="mb-1 block text-xs text-text-muted"
                htmlFor="eval-session-import-id"
              >
                会话 ID
              </label>
              <Input
                id="eval-session-import-id"
                placeholder="ses_..."
                value={sessionId}
                onChange={(e) => setSessionId(e.target.value)}
              />
            </div>
            <Button
              type="submit"
              size="sm"
              variant="secondary"
              disabled={previewMutation.isPending}
            >
              预览
            </Button>
          </form>
          {formError ? <InlineAlert variant="danger">{formError}</InlineAlert> : null}
          {previewMutation.isError ? (
            <InlineAlert variant="danger">
              {adminErrorMessage(previewMutation.error)}
            </InlineAlert>
          ) : null}
          {preview ? (
            <div className="space-y-2 text-xs">
              <p>
                <span className={ADMIN_MUTED_CLASS}>建议 Key：</span>
                <span className="font-mono">{preview.suggested_case_key}</span>
              </p>
              <p>
                <span className={ADMIN_MUTED_CLASS}>建议标题：</span>
                {preview.suggested_title}
              </p>
              <p>
                <span className={ADMIN_MUTED_CLASS}>对话轮次：</span>
                {preview.turns.length} · <span className={ADMIN_MUTED_CLASS}>工具 Mock：</span>
                {preview.suggested_tool_mocks.length} ·{" "}
                <span className={ADMIN_MUTED_CLASS}>建议评分器：</span>
                {preview.suggested_graders.length}
              </p>
              <p>
                <span className={ADMIN_MUTED_CLASS}>观测到的工具：</span>
                {preview.observed_tools.join("、") || "—"}
              </p>
              <p>
                <span className={ADMIN_MUTED_CLASS}>脱敏命中：</span>
                {preview.redactions.length === 0
                  ? "无"
                  : preview.redactions
                      .map((hit) => `${hit.type}×${hit.count}`)
                      .join("、")}
              </p>
            </div>
          ) : null}
          {importMutation.isError ? (
            <InlineAlert variant="danger">
              {adminErrorMessage(importMutation.error)}
            </InlineAlert>
          ) : null}
        </DialogBody>
        <DialogFooter>
          <Button type="button" variant="ghost" onClick={() => handleOpenChange(false)}>
            取消
          </Button>
          <Button
            type="button"
            disabled={!preview || importMutation.isPending}
            onClick={handleImport}
          >
            {importMutation.isPending ? "导入中…" : "确认导入"}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
