import { useQuery } from "@tanstack/react-query";
import {
  Badge,
  Dialog,
  DialogBody,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "../../shared/ui";
import { StateDiffViewer } from "../studio/timetravel/StateDiffViewer";
import { getEvalCaseBranchDiff } from "./api";

export interface BranchTrajectoryDiffDrawerProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  experimentId: string;
  caseKey: string | null;
  treatmentVariantKey?: string;
}

export function BranchTrajectoryDiffDrawer({
  open,
  onOpenChange,
  experimentId,
  caseKey,
  treatmentVariantKey,
}: BranchTrajectoryDiffDrawerProps) {
  const diffQuery = useQuery({
    queryKey: ["eval-branch-diff", experimentId, caseKey, treatmentVariantKey],
    queryFn: () =>
      getEvalCaseBranchDiff(experimentId, caseKey ?? "", treatmentVariantKey),
    enabled: open && Boolean(experimentId) && Boolean(caseKey),
  });

  const data = diffQuery.data;

  return (
    <Dialog onOpenChange={onOpenChange} open={open}>
      <DialogContent className="max-w-4xl">
        <DialogHeader>
          <DialogTitle>双分支轨迹与 Channel State Diff</DialogTitle>
          <DialogDescription>
            样本：{caseKey ?? "-"}（Control vs {treatmentVariantKey ?? "Treatment"}）
          </DialogDescription>
        </DialogHeader>
        <DialogBody className="flex flex-col gap-3">
          {diffQuery.isLoading ? (
            <div className="text-xs text-text-secondary">正在加载分支差异...</div>
          ) : data ? (
            <>
              <div className="grid grid-cols-2 gap-3 text-xs">
                <div className="rounded-lg border border-border-subtle p-3">
                  <div className="font-semibold text-text-primary">
                    Control ({data.control_variant_key})
                  </div>
                  <div className="mt-1 font-mono text-[11px] text-text-secondary">
                    branch: {data.control_branch_id ?? "-"}
                  </div>
                  <div className="mt-2 flex flex-wrap gap-1">
                    {data.control_nodes.map((n, i) => (
                      <Badge
                        key={`${n}-${i}`}
                        variant={
                          data.first_divergent_index === i ? "warning" : "neutral"
                        }
                      >
                        {n}
                      </Badge>
                    ))}
                  </div>
                </div>
                <div className="rounded-lg border border-border-subtle p-3">
                  <div className="font-semibold text-text-primary">
                    Treatment ({data.treatment_variant_key})
                  </div>
                  <div className="mt-1 font-mono text-[11px] text-text-secondary">
                    branch: {data.treatment_branch_id ?? "-"}
                  </div>
                  <div className="mt-2 flex flex-wrap gap-1">
                    {data.treatment_nodes.map((n, i) => (
                      <Badge
                        key={`${n}-${i}`}
                        variant={
                          data.added_nodes.includes(n)
                            ? "success"
                            : data.first_divergent_index === i
                              ? "warning"
                              : "neutral"
                        }
                      >
                        {n}
                      </Badge>
                    ))}
                  </div>
                </div>
              </div>
              <StateDiffViewer
                diff={{
                  checkpoint_id: data.treatment_head_checkpoint_id ?? "",
                  compare_to_checkpoint_id: data.control_head_checkpoint_id,
                  checkpoint_ns: "",
                  thread_id: data.treatment_thread_id ?? "",
                  superstep: 0,
                  diffs: data.channel_diffs.map((d) => ({
                    channel: d.channel,
                    status: d.status as
                      | "ADDED"
                      | "REMOVED"
                      | "MODIFIED"
                      | "UNCHANGED",
                    before_version: null,
                    after_version: null,
                    before: d.before,
                    after: d.after,
                  })),
                }}
              />
            </>
          ) : null}
        </DialogBody>
      </DialogContent>
    </Dialog>
  );
}
