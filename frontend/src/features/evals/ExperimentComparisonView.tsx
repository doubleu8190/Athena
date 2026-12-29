import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
import { ADMIN_SECTION_CLASS, Badge, Button } from "../../shared/ui";
import { getEvalExperimentReport } from "./api";
import { BranchTrajectoryDiffDrawer } from "./BranchTrajectoryDiffDrawer";
import { formatPercent } from "./model";

export interface ExperimentComparisonViewProps {
  experimentId: string;
  onBack: () => void;
}

export function ExperimentComparisonView({
  experimentId,
  onBack,
}: ExperimentComparisonViewProps) {
  const [filter, setFilter] = useState<"all" | "regressed" | "improved" | "diverged">("all");
  const [diffCaseKey, setDiffCaseKey] = useState<string | null>(null);

  const reportQuery = useQuery({
    queryKey: ["eval-experiment-report", experimentId],
    queryFn: () => getEvalExperimentReport(experimentId),
    refetchInterval: (q) => {
      const status = q.state.data?.experiment.status;
      return status === "queued" || status === "running" ? 3000 : false;
    },
  });

  if (reportQuery.isLoading || !reportQuery.data) {
    return <div className="text-xs text-text-secondary">正在加载实验对比报告...</div>;
  }

  const { experiment, deltas, cases } = reportQuery.data;
  const filteredCases =
    filter === "all" ? cases : cases.filter((c) => c.outcome_kind === filter);

  return (
    <section className={ADMIN_SECTION_CLASS}>
      <div className="flex flex-col gap-4">
        <div className="flex items-center justify-between">
        <div>
          <Button onClick={onBack} size="sm" variant="ghost">
            ← 返回实验列表
          </Button>
          <h3 className="mt-1 text-base font-semibold text-text-primary">
            {experiment.name}
          </h3>
          <div className="text-xs text-text-secondary">
            模式：{experiment.mode} · 状态：{experiment.status}
          </div>
        </div>
        <a
          className="rounded-md border border-border-subtle px-3 py-1.5 text-xs text-text-primary hover:bg-surface-subtle"
          href={`/api/v1/admin/evals/experiments/${encodeURIComponent(experiment.id)}/report.md`}
          rel="noreferrer"
          target="_blank"
        >
          导出 Markdown 报告
        </a>
      </div>

      <div className="grid grid-cols-1 gap-3 md:grid-cols-2">
        {experiment.variants.map((v) => {
          const delta = deltas.find((d) => d.variant_key === v.variant_key);
          return (
            <div
              className="rounded-xl border border-border-subtle bg-canvas p-3 text-xs"
              key={v.id}
            >
              <div className="flex items-center justify-between">
                <span className="font-semibold text-text-primary">
                  {v.label} ({v.variant_key})
                </span>
                <Badge variant={v.is_control ? "neutral" : "brand"}>
                  {v.is_control ? "Control" : "Treatment"}
                </Badge>
              </div>
              <div className="mt-2 grid grid-cols-3 gap-2">
                <div>
                  <div className="text-text-secondary">通过率</div>
                  <div className="font-mono font-semibold">
                    {formatPercent(v.pass_rate)}
                  </div>
                </div>
                <div>
                  <div className="text-text-secondary">平均分</div>
                  <div className="font-mono font-semibold">
                    {v.mean_score.toFixed(3)}
                  </div>
                </div>
                <div>
                  <div className="text-text-secondary">平均 Supersteps</div>
                  <div className="font-mono font-semibold">
                    {v.avg_supersteps.toFixed(2)}
                  </div>
                </div>
              </div>
              {delta ? (
                <div className="mt-2 flex flex-wrap gap-2 text-[11px]">
                  <span
                    className={
                      delta.pass_rate_delta >= 0
                        ? "text-emerald-700"
                        : "text-rose-700"
                    }
                  >
                    Δ通过率: {(delta.pass_rate_delta * 100).toFixed(2)}%
                  </span>
                  <span className="text-emerald-700">
                    提升: {delta.improved_count}
                  </span>
                  <span className="text-rose-700">
                    回归: {delta.regressed_count}
                  </span>
                </div>
              ) : null}
            </div>
          );
        })}
      </div>

      <div className="flex items-center gap-2">
        {(["all", "regressed", "improved", "diverged"] as const).map((k) => (
          <Button
            key={k}
            onClick={() => setFilter(k)}
            size="sm"
            variant={filter === k ? "secondary" : "ghost"}
          >
            {k === "all"
              ? "全部"
              : k === "regressed"
                ? "仅看回归"
                : k === "improved"
                  ? "仅看提升"
                  : "路径分歧"}
          </Button>
        ))}
      </div>

      <div className="overflow-x-auto rounded-xl border border-border-subtle">
        <table className="w-full text-left text-xs">
          <thead className="bg-surface-subtle/50 text-text-secondary">
            <tr>
              <th className="px-3 py-2">样本</th>
              <th className="px-3 py-2">结果</th>
              {experiment.variants.map((v) => (
                <th className="px-3 py-2" key={v.variant_key}>
                  {v.label}
                </th>
              ))}
              <th className="px-3 py-2">操作</th>
            </tr>
          </thead>
          <tbody>
            {filteredCases.map((row) => (
              <tr
                className="border-t border-border-subtle"
                key={row.case_key}
              >
                <td className="px-3 py-2 font-mono">{row.case_key}</td>
                <td className="px-3 py-2">
                  <Badge
                    variant={
                      row.outcome_kind === "regressed"
                        ? "danger"
                        : row.outcome_kind === "improved"
                          ? "success"
                          : row.outcome_kind === "diverged"
                            ? "warning"
                            : "neutral"
                    }
                  >
                    {row.outcome_kind}
                  </Badge>
                </td>
                {experiment.variants.map((v) => {
                  const outcome = row.variants[v.variant_key];
                  return (
                    <td className="px-3 py-2" key={v.variant_key}>
                      {outcome ? (
                        <div className="flex flex-col gap-0.5">
                          <span>
                            {outcome.passed ? "PASS" : outcome.passed === false ? "FAIL" : outcome.status}
                            {outcome.score != null ? ` (${outcome.score.toFixed(2)})` : ""}
                          </span>
                          {outcome.added_nodes.length > 0 ? (
                            <span className="font-mono text-[10px] text-emerald-700">
                              +{outcome.added_nodes.join(",")}
                            </span>
                          ) : null}
                          {outcome.removed_nodes.length > 0 ? (
                            <span className="font-mono text-[10px] text-rose-700">
                              -{outcome.removed_nodes.join(",")}
                            </span>
                          ) : null}
                        </div>
                      ) : (
                        "-"
                      )}
                    </td>
                  );
                })}
                <td className="px-3 py-2">
                  <Button
                    onClick={() => setDiffCaseKey(row.case_key)}
                    size="sm"
                    variant="ghost"
                  >
                    轨迹对比
                  </Button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      <BranchTrajectoryDiffDrawer
        caseKey={diffCaseKey}
        experimentId={experimentId}
        onOpenChange={(open) => {
          if (!open) setDiffCaseKey(null);
        }}
        open={Boolean(diffCaseKey)}
      />
      </div>
    </section>
  );
}
