import { useEffect, useState } from "react";
import {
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
import { createForkReplayExperiment } from "./api";
import type { EvalCaseGraderDef, EvalExperiment } from "./model";
import { TrajectoryAssertionEditor } from "./TrajectoryAssertionEditor";

export interface ForkReplayWizardModalProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  defaultThreadId?: string;
  defaultCheckpointId?: string;
  defaultGraphVersionId?: string;
  onCreated?: (exp: EvalExperiment) => void;
}

export function ForkReplayWizardModal({
  open,
  onOpenChange,
  defaultThreadId = "",
  defaultCheckpointId = "",
  defaultGraphVersionId = "",
  onCreated,
}: ForkReplayWizardModalProps) {
  const [name, setName] = useState("Checkpoint A/B 分叉评测");
  const [threadId, setThreadId] = useState(defaultThreadId);
  const [checkpointId, setCheckpointId] = useState(defaultCheckpointId);
  const [controlGraph, setControlGraph] = useState(defaultGraphVersionId);
  const [controlPrompt, setControlPrompt] = useState("");
  const [treatmentGraph, setTreatmentGraph] = useState(defaultGraphVersionId);
  const [treatmentPrompt, setTreatmentPrompt] = useState("");
  const [graders, setGraders] = useState<EvalCaseGraderDef[]>([]);
  const [error, setError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  useEffect(() => {
    if (open) {
      setThreadId(defaultThreadId);
      setCheckpointId(defaultCheckpointId);
      setControlGraph(defaultGraphVersionId);
      setTreatmentGraph(defaultGraphVersionId);
      setError(null);
    }
  }, [open, defaultThreadId, defaultCheckpointId, defaultGraphVersionId]);

  async function handleSubmit() {
    setError(null);
    setSubmitting(true);
    try {
      const exp = await createForkReplayExperiment({
        name: name.trim(),
        samples: [
          {
            thread_id: threadId.trim(),
            checkpoint_id: checkpointId.trim(),
            apply_redaction: true,
          },
        ],
        variants: [
          {
            variant_key: "control",
            label: "Control (v1)",
            is_control: true,
            execution_overrides: {
              ...(controlGraph.trim()
                ? { graph_version_id: controlGraph.trim() }
                : {}),
              ...(controlPrompt.trim()
                ? { prompt_version_id: controlPrompt.trim() }
                : {}),
            },
          },
          {
            variant_key: "treatment",
            label: "Treatment (v2)",
            is_control: false,
            execution_overrides: {
              ...(treatmentGraph.trim()
                ? { graph_version_id: treatmentGraph.trim() }
                : {}),
              ...(treatmentPrompt.trim()
                ? { prompt_version_id: treatmentPrompt.trim() }
                : {}),
            },
          },
        ],
        graders,
        trials_per_case: 1,
      });
      onCreated?.(exp);
      onOpenChange(false);
    } catch (e) {
      setError(e instanceof Error ? e.message : "发起 A/B 分叉回放失败");
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <Dialog onOpenChange={onOpenChange} open={open}>
      <DialogContent className="max-w-2xl">
        <DialogHeader>
          <DialogTitle>发起 Checkpoint A/B 分叉回放实验</DialogTitle>
          <DialogDescription>
            从同一历史 Checkpoint 并发派生 Control 与 Treatment 隔离分支，自动输出路径与 State Diff 对比报告。
          </DialogDescription>
        </DialogHeader>
        <DialogBody className="flex flex-col gap-3">
          {error ? <InlineAlert variant="danger">{error}</InlineAlert> : null}
          <Input
            onChange={(e) => setName(e.target.value)}
            placeholder="实验名称"
            value={name}
          />
          <div className="grid grid-cols-2 gap-2">
            <Input
              onChange={(e) => setThreadId(e.target.value)}
              placeholder="源 Thread ID"
              value={threadId}
            />
            <Input
              onChange={(e) => setCheckpointId(e.target.value)}
              placeholder="源 Checkpoint ID"
              value={checkpointId}
            />
          </div>
          <div className="grid grid-cols-2 gap-3 rounded-lg border border-border-subtle p-3">
            <div className="flex flex-col gap-2">
              <div className="text-xs font-semibold text-text-primary">
                Control 变体
              </div>
              <Input
                onChange={(e) => setControlGraph(e.target.value)}
                placeholder="Graph Version ID（可选）"
                value={controlGraph}
              />
              <Input
                onChange={(e) => setControlPrompt(e.target.value)}
                placeholder="Prompt Version ID（可选）"
                value={controlPrompt}
              />
            </div>
            <div className="flex flex-col gap-2">
              <div className="text-xs font-semibold text-text-primary">
                Treatment 变体
              </div>
              <Input
                onChange={(e) => setTreatmentGraph(e.target.value)}
                placeholder="Graph Version ID（可选）"
                value={treatmentGraph}
              />
              <Input
                onChange={(e) => setTreatmentPrompt(e.target.value)}
                placeholder="Prompt Version ID（可选）"
                value={treatmentPrompt}
              />
            </div>
          </div>
          <TrajectoryAssertionEditor onChange={setGraders} value={graders} />
        </DialogBody>
        <DialogFooter>
          <Button onClick={() => onOpenChange(false)} variant="ghost">
            取消
          </Button>
          <Button
            disabled={submitting || !threadId.trim() || !checkpointId.trim()}
            onClick={handleSubmit}
          >
            启动 A/B 分叉实验
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
