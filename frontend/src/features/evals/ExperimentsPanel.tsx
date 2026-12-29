import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import {
  ADMIN_CARD_CLASS,
  ADMIN_CARD_LIST_CLASS,
  ADMIN_DATA_COUNT_CLASS,
  ADMIN_SECTION_CLASS,
  ADMIN_SECTION_HEADING_CLASS,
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
  PAGE_LOADING_CLASS,
} from "../../shared/ui";
import {
  cancelEvalExperiment,
  createDatasetExperiment,
  listEvalExperiments,
} from "./api";
import { ExperimentComparisonView } from "./ExperimentComparisonView";
import { ForkReplayWizardModal } from "./ForkReplayWizardModal";

export function ExperimentsPanel() {
  const queryClient = useQueryClient();
  const [selectedExpId, setSelectedExpId] = useState<string | null>(null);
  const [wizardOpen, setWizardOpen] = useState(false);
  const [datasetExpOpen, setDatasetExpOpen] = useState(false);
  const [datasetExpName, setDatasetExpName] = useState("数据集 A/B 实验");
  const [datasetId, setDatasetId] = useState("");
  const [datasetVersionId, setDatasetVersionId] = useState("");
  const [controlModel, setControlModel] = useState("");
  const [treatmentModel, setTreatmentModel] = useState("");
  const [formError, setFormError] = useState<string | null>(null);

  const listQuery = useQuery({
    queryKey: ["eval-experiments"],
    queryFn: () => listEvalExperiments(1, 20),
    refetchInterval: 5000,
  });

  const cancelMutation = useMutation({
    mutationFn: (id: string) => cancelEvalExperiment(id),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: ["eval-experiments"] });
    },
  });

  const createDatasetMutation = useMutation({
    mutationFn: () =>
      createDatasetExperiment({
        name: datasetExpName.trim(),
        dataset_id: datasetId.trim(),
        dataset_version_id: datasetVersionId.trim(),
        variants: [
          {
            variant_key: "control",
            label: "Control",
            is_control: true,
            execution_overrides: controlModel.trim()
              ? { model_profile_id: controlModel.trim() }
              : {},
          },
          {
            variant_key: "treatment",
            label: "Treatment",
            is_control: false,
            execution_overrides: treatmentModel.trim()
              ? { model_profile_id: treatmentModel.trim() }
              : {},
          },
        ],
        trials_per_case: 1,
      }),
    onSuccess: (exp) => {
      void queryClient.invalidateQueries({ queryKey: ["eval-experiments"] });
      setDatasetExpOpen(false);
      setFormError(null);
      setSelectedExpId(exp.id);
    },
    onError: (e) => {
      setFormError(e instanceof Error ? e.message : "创建数据集 A/B 实验失败");
    },
  });

  if (selectedExpId) {
    return (
      <ExperimentComparisonView
        experimentId={selectedExpId}
        onBack={() => setSelectedExpId(null)}
      />
    );
  }

  const items = listQuery.data?.items ?? [];

  return (
    <section className={ADMIN_SECTION_CLASS}>
      <header className={ADMIN_SECTION_HEADING_CLASS}>
        <div className="flex flex-wrap items-center gap-2">
          <h2>多版本 A/B 实验台</h2>
          <span className={ADMIN_DATA_COUNT_CLASS}>共 {items.length} 个</span>
        </div>
        <div className="flex shrink-0 flex-wrap items-center gap-2">
          <Button
            onClick={() => setDatasetExpOpen(true)}
            size="sm"
            variant="secondary"
          >
            新建数据集 A/B 实验
          </Button>
          <Button onClick={() => setWizardOpen(true)} size="sm" variant="primary">
            新建分叉回放 A/B 实验
          </Button>
        </div>
      </header>

      {listQuery.isLoading ? (
        <p className={PAGE_LOADING_CLASS}>加载 A/B 实验中…</p>
      ) : items.length === 0 ? (
        <EmptyState
          className="border-0 bg-transparent"
          compact
          description="从任意历史 Checkpoint 或已发布数据集版本派生多组变体进行对比评测。"
          title="暂无 A/B 实验"
        />
      ) : (
        <ul className={ADMIN_CARD_LIST_CLASS}>
          {items.map((exp) => {
            const canCancel = exp.status === "queued" || exp.status === "running";
            return (
              <li
                className={ADMIN_CARD_CLASS}
                key={exp.id}
              >
                <div className="flex items-center justify-between gap-3">
                  <button
                    className="flex min-w-0 flex-1 flex-col items-start text-left"
                    onClick={() => setSelectedExpId(exp.id)}
                    type="button"
                  >
                    <div className="flex w-full flex-wrap items-center gap-2">
                      <span className="font-semibold text-text-primary">
                        {exp.name}
                      </span>
                      <Badge variant="neutral">{exp.status}</Badge>
                    </div>
                    <div className="mt-1 text-xs text-text-secondary">
                      {exp.mode} · 变体数：{exp.variants.length}
                    </div>
                  </button>
                  {canCancel ? (
                    <Button
                      disabled={cancelMutation.isPending}
                      onClick={() => cancelMutation.mutate(exp.id)}
                      size="sm"
                      variant="secondary"
                    >
                      取消
                    </Button>
                  ) : null}
                </div>
              </li>
            );
          })}
        </ul>
      )}

      <ForkReplayWizardModal
        onCreated={(exp) => {
          void queryClient.invalidateQueries({ queryKey: ["eval-experiments"] });
          setSelectedExpId(exp.id);
        }}
        onOpenChange={setWizardOpen}
        open={wizardOpen}
      />

      <Dialog onOpenChange={setDatasetExpOpen} open={datasetExpOpen}>
        <DialogContent className="max-w-lg">
          <DialogHeader>
            <DialogTitle>新建数据集 A/B 实验</DialogTitle>
            <DialogDescription>
              基于指定已发布数据集版本并发创建 Control 与 Treatment 两个变体运行。
            </DialogDescription>
          </DialogHeader>
          <DialogBody className="flex flex-col gap-2.5">
            {formError ? (
              <InlineAlert variant="danger">{formError}</InlineAlert>
            ) : null}
            <Input
              onChange={(e) => setDatasetExpName(e.target.value)}
              placeholder="实验名称"
              value={datasetExpName}
            />
            <Input
              onChange={(e) => setDatasetId(e.target.value)}
              placeholder="Dataset ID"
              value={datasetId}
            />
            <Input
              onChange={(e) => setDatasetVersionId(e.target.value)}
              placeholder="Dataset Version ID"
              value={datasetVersionId}
            />
            <div className="grid grid-cols-2 gap-2">
              <Input
                onChange={(e) => setControlModel(e.target.value)}
                placeholder="Control Model ID（可选）"
                value={controlModel}
              />
              <Input
                onChange={(e) => setTreatmentModel(e.target.value)}
                placeholder="Treatment Model ID（可选）"
                value={treatmentModel}
              />
            </div>
          </DialogBody>
          <DialogFooter>
            <Button onClick={() => setDatasetExpOpen(false)} variant="ghost">
              取消
            </Button>
            <Button
              disabled={
                createDatasetMutation.isPending ||
                !datasetId.trim() ||
                !datasetVersionId.trim()
              }
              onClick={() => createDatasetMutation.mutate()}
            >
              启动实验
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </section>
  );
}
