package com.athena.eval.experiment;

import com.athena.eval.entity.EvalExperimentEntity;
import com.athena.eval.entity.EvalExperimentVariantEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.entity.ExperimentSummaryDiff;
import com.athena.eval.entity.ExperimentSummaryDiff.VariantDiffItem;
import com.athena.eval.enums.EvalExperimentStatus;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.experiment.EvalExperimentModels.CaseComparisonRow;
import com.athena.eval.experiment.EvalExperimentModels.CaseVariantOutcome;
import com.athena.eval.experiment.EvalExperimentModels.ExperimentReportResponse;
import com.athena.eval.experiment.EvalExperimentModels.ExperimentResponse;
import com.athena.eval.experiment.EvalExperimentModels.VariantDelta;
import com.athena.eval.experiment.EvalExperimentModels.VariantSummary;
import com.athena.eval.mapper.EvalExperimentMapper;
import com.athena.eval.mapper.EvalExperimentVariantMapper;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.service.EvalAuthHelper;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class EvalExperimentReportService {

    private final EvalExperimentMapper experimentMapper;
    private final EvalExperimentVariantMapper variantMapper;
    private final EvalVersionCaseMapper versionCaseMapper;
    private final EvalRunMapper evalRunMapper;
    private final EvalTrialMapper evalTrialMapper;

    @Autowired
    public EvalExperimentReportService(
            EvalExperimentMapper experimentMapper,
            EvalExperimentVariantMapper variantMapper,
            EvalVersionCaseMapper versionCaseMapper,
            EvalRunMapper evalRunMapper,
            EvalTrialMapper evalTrialMapper) {
        this.experimentMapper = experimentMapper;
        this.variantMapper = variantMapper;
        this.versionCaseMapper = versionCaseMapper;
        this.evalRunMapper = evalRunMapper;
        this.evalTrialMapper = evalTrialMapper;
    }

    public ExperimentResponse toExperimentResponse(EvalExperimentEntity exp) {
        List<EvalExperimentVariantEntity> variants = variantMapper.listByExperimentId(exp.getId());
        List<VariantSummary> summaries = variants.stream().map(this::summarizeVariant).toList();
        return new ExperimentResponse(
                exp.getId(),
                exp.getName(),
                exp.getDescription(),
                exp.getMode(),
                exp.getDatasetId(),
                exp.getDatasetVersionId(),
                exp.getControlVariantId(),
                exp.getStatus(),
                summaries,
                toSummaryDiffMap(exp.getSummaryDiff()),
                exp.getCreatedBy(),
                exp.getCreatedAt(),
                exp.getFinishedAt());
    }

    public ExperimentSummaryDiff computeSummaryDiff(List<EvalExperimentVariantEntity> variants) {
        if (variants.size() < 2) {
            return ExperimentSummaryDiff.EMPTY;
        }
        List<VariantSummary> summaries = variants.stream().map(this::summarizeVariant).toList();
        VariantSummary control = summaries.stream()
                .filter(VariantSummary::isControl)
                .findFirst()
                .orElse(summaries.getFirst());
        List<VariantDiffItem> variantDiffs = new ArrayList<>();
        for (VariantSummary vs : summaries) {
            if (vs.variantKey().equals(control.variantKey())) {
                continue;
            }
            variantDiffs.add(new VariantDiffItem(
                    vs.variantKey(),
                    round4(vs.passRate() - control.passRate()),
                    round4(vs.meanScore() - control.meanScore()),
                    round4(vs.avgSupersteps() - control.avgSupersteps()),
                    vs.totalCostUsd().subtract(control.totalCostUsd()).toPlainString()));
        }
        return new ExperimentSummaryDiff(control.variantKey(), variantDiffs);
    }

    public EvalExperimentStatus computeExperimentStatus(List<EvalExperimentVariantEntity> variants) {
        if (variants.isEmpty()) {
            return EvalExperimentStatus.QUEUED;
        }
        int completedCount = 0;
        int failedCount = 0;
        int cancelledCount = 0;
        int runningCount = 0;
        for (EvalExperimentVariantEntity v : variants) {
            EvalRunEntity run = evalRunMapper.selectById(v.getEvalRunId());
            EvalRunStatus st = run == null ? null : run.getStatus();
            if (st == EvalRunStatus.COMPLETED) {
                completedCount++;
            } else if (st == EvalRunStatus.FAILED || st == EvalRunStatus.BUDGET_EXCEEDED) {
                failedCount++;
            } else if (st == EvalRunStatus.CANCELLED) {
                cancelledCount++;
            } else if (st == EvalRunStatus.RUNNING) {
                runningCount++;
            }
        }
        return resolveExperimentStatus(variants.size(), completedCount, failedCount, cancelledCount, runningCount);
    }

    public ExperimentReportResponse getExperimentReport(AuthContext actor, String experimentId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalExperimentEntity exp = experimentMapper.selectById(experimentId);
        if (exp == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_experiment_not_found");
        }
        ExperimentResponse expResp = toExperimentResponse(exp);
        List<EvalExperimentVariantEntity> variants = variantMapper.listByExperimentId(exp.getId());
        if (variants.isEmpty()) {
            return new ExperimentReportResponse(expResp, List.of(), List.of());
        }
        EvalExperimentVariantEntity control = variants.stream()
                .filter(v -> Boolean.TRUE.equals(v.getIsControl()))
                .findFirst()
                .orElse(variants.getFirst());

        Map<String, EvalVersionCaseEntity> versionCaseById = loadVersionCaseMap(exp.getDatasetVersionId());
        Map<String, Map<String, EvalTrialEntity>> groupedTrials = groupTrialsByCaseAndVariant(variants, versionCaseById);

        List<CaseComparisonRow> rows = new ArrayList<>();
        Map<String, int[]> counters = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, EvalTrialEntity>> entry : groupedTrials.entrySet()) {
            rows.add(buildCaseComparisonRow(entry.getKey(), entry.getValue(), control, variants, versionCaseById, counters));
        }
        List<VariantDelta> deltas = buildVariantDeltas(expResp.variants(), control.getVariantKey(), counters);
        return new ExperimentReportResponse(expResp, deltas, rows);
    }

    public String generateExperimentMarkdownSummary(
            AuthContext actor, String experimentId, Double minPassRate, Integer maxRegressionCount) {
        ExperimentReportResponse report = getExperimentReport(actor, experimentId);
        StringBuilder md = new StringBuilder();
        md.append("# Eval A/B Experiment Report: ").append(report.experiment().name()).append("\n\n");
        md.append("- Experiment ID: `").append(report.experiment().id()).append("`\n");
        md.append("- Mode: `").append(report.experiment().mode().value()).append("`\n");
        md.append("- Status: `").append(report.experiment().status().value()).append("`\n\n");
        appendVariantsSummarySection(md, report.experiment().variants());
        if (!report.deltas().isEmpty()) {
            appendDeltasSection(md, report, minPassRate, maxRegressionCount);
        }
        return md.toString();
    }

    private static void appendVariantsSummarySection(StringBuilder md, List<VariantSummary> variants) {
        md.append("## Variants Summary\n\n");
        md.append("| Variant | Role | Pass Rate | Mean Score | Avg Supersteps | P50 Latency (ms) | Cost (USD) |\n");
        md.append("| :--- | :--- | ---: | ---: | ---: | ---: | ---: |\n");
        for (VariantSummary v : variants) {
            md.append("| ").append(v.label()).append(" (`").append(v.variantKey()).append("`)")
                    .append(" | ").append(v.isControl() ? "Control" : "Treatment")
                    .append(" | ").append(String.format("%.2f%%", v.passRate() * 100.0))
                    .append(" | ").append(String.format("%.4f", v.meanScore()))
                    .append(" | ").append(String.format("%.2f", v.avgSupersteps()))
                    .append(" | ").append(v.p50LatencyMs())
                    .append(" | $").append(v.totalCostUsd().toPlainString())
                    .append(" |\n");
        }
    }

    private static void appendDeltasSection(
            StringBuilder md, ExperimentReportResponse report, Double minPassRate, Integer maxRegressionCount) {
        md.append("\n## Deltas vs Control\n\n");
        md.append("| Variant | Pass Rate Δ | Mean Score Δ | Supersteps Δ | Improved | Regressed | Unchanged |\n");
        md.append("| :--- | ---: | ---: | ---: | ---: | ---: | ---: |\n");
        boolean gateFailed = false;
        for (VariantDelta d : report.deltas()) {
            md.append("| `").append(d.variantKey()).append("`")
                    .append(" | ").append(String.format("%+.2f%%", d.passRateDelta() * 100.0))
                    .append(" | ").append(String.format("%+.4f", d.meanScoreDelta()))
                    .append(" | ").append(String.format("%+.2f", d.avgSuperstepsDelta()))
                    .append(" | ").append(d.improvedCount())
                    .append(" | ").append(d.regressedCount())
                    .append(" | ").append(d.unchangedCount())
                    .append(" |\n");
            if (maxRegressionCount != null && d.regressedCount() > maxRegressionCount) {
                gateFailed = true;
            }
        }
        if (minPassRate != null) {
            for (VariantSummary v : report.experiment().variants()) {
                if (!v.isControl() && v.passRate() < minPassRate) {
                    gateFailed = true;
                }
            }
        }
        if (minPassRate != null || maxRegressionCount != null) {
            md.append("\n**Gate Status**: ").append(gateFailed ? "FAILED" : "PASSED").append("\n");
        }
    }

    private VariantSummary summarizeVariant(EvalExperimentVariantEntity v) {
        EvalRunEntity run = evalRunMapper.selectById(v.getEvalRunId());
        List<EvalTrialEntity> trials = evalTrialMapper.selectList(
                new LambdaQueryWrapper<EvalTrialEntity>().eq(EvalTrialEntity::getEvalRunId, v.getEvalRunId()));
        int total = trials.size();
        int completed = 0;
        int passed = 0;
        double scoreSum = 0.0;
        int scoreCount = 0;
        long inputSum = 0L;
        long outputSum = 0L;
        double stepSum = 0.0;
        BigDecimal costSum = BigDecimal.ZERO;
        List<Long> latencies = new ArrayList<>();
        for (EvalTrialEntity t : trials) {
            if (t.getStatus() == EvalTrialStatus.COMPLETED) {
                completed++;
            }
            if (Boolean.TRUE.equals(t.getFinalPassed())) {
                passed++;
            }
            if (t.getAutoScore() != null) {
                scoreSum += t.getAutoScore().doubleValue();
                scoreCount++;
            }
            inputSum += t.getInputTokens() == null ? 0 : t.getInputTokens();
            outputSum += t.getOutputTokens() == null ? 0 : t.getOutputTokens();
            stepSum += t.getSuperstepCount() == null ? 0 : t.getSuperstepCount();
            costSum = costSum.add(t.getTotalCostUsd() == null ? BigDecimal.ZERO : t.getTotalCostUsd());
            if (t.getLatencyMs() != null) {
                latencies.add(t.getLatencyMs());
            }
        }
        Collections.sort(latencies);
        return new VariantSummary(
                v.getId(),
                v.getVariantKey(),
                v.getLabel(),
                Boolean.TRUE.equals(v.getIsControl()),
                v.getEvalRunId(),
                run == null || run.getStatus() == null ? null : run.getStatus().value(),
                v.getOverrideGraphVersionId(),
                v.getOverrideModelProfileId(),
                v.getOverridePromptVersionId(),
                total,
                completed,
                passed,
                total > 0 ? round4((double) passed / total) : 0.0,
                scoreCount > 0 ? round4(scoreSum / scoreCount) : 0.0,
                percentile(latencies, 0.50),
                percentile(latencies, 0.95),
                total > 0 ? round4(stepSum / total) : 0.0,
                inputSum,
                outputSum,
                costSum.setScale(6, RoundingMode.HALF_UP));
    }

    private Map<String, EvalVersionCaseEntity> loadVersionCaseMap(String datasetVersionId) {
        Map<String, EvalVersionCaseEntity> map = new LinkedHashMap<>();
        if (datasetVersionId == null) {
            return map;
        }
        for (EvalVersionCaseEntity vc : versionCaseMapper.selectList(
                new LambdaQueryWrapper<EvalVersionCaseEntity>()
                        .eq(EvalVersionCaseEntity::getDatasetVersionId, datasetVersionId))) {
            map.put(vc.getId(), vc);
        }
        return map;
    }

    private Map<String, Map<String, EvalTrialEntity>> groupTrialsByCaseAndVariant(
            List<EvalExperimentVariantEntity> variants, Map<String, EvalVersionCaseEntity> versionCaseById) {
        Map<String, Map<String, EvalTrialEntity>> grouped = new LinkedHashMap<>();
        for (EvalExperimentVariantEntity v : variants) {
            List<EvalTrialEntity> trials = evalTrialMapper.selectList(
                    new LambdaQueryWrapper<EvalTrialEntity>()
                            .eq(EvalTrialEntity::getEvalRunId, v.getEvalRunId())
                            .orderByAsc(EvalTrialEntity::getTrialIndex));
            for (EvalTrialEntity t : trials) {
                EvalVersionCaseEntity vc = versionCaseById.get(t.getVersionCaseId());
                String caseKey = vc != null ? vc.getCaseKey() : t.getVersionCaseId();
                grouped.computeIfAbsent(caseKey, k -> new LinkedHashMap<>())
                        .putIfAbsent(v.getVariantKey(), t);
            }
        }
        return grouped;
    }

    private static CaseComparisonRow buildCaseComparisonRow(
            String caseKey,
            Map<String, EvalTrialEntity> varTrials,
            EvalExperimentVariantEntity control,
            List<EvalExperimentVariantEntity> variants,
            Map<String, EvalVersionCaseEntity> versionCaseById,
            Map<String, int[]> counters) {
        EvalTrialEntity ctrlTrial = varTrials.get(control.getVariantKey());
        List<String> ctrlNodes = safeNodes(ctrlTrial);
        String title = ctrlTrial != null && versionCaseById.containsKey(ctrlTrial.getVersionCaseId())
                ? versionCaseById.get(ctrlTrial.getVersionCaseId()).getTitle()
                : caseKey;

        Map<String, CaseVariantOutcome> outcomes = new LinkedHashMap<>();
        String rowKind = "unchanged";
        for (EvalExperimentVariantEntity v : variants) {
            EvalTrialEntity t = varTrials.get(v.getVariantKey());
            if (t == null) {
                continue;
            }
            List<String> nodes = safeNodes(t);
            List<String> added = nodes.stream().filter(n -> !ctrlNodes.contains(n)).toList();
            List<String> removed = ctrlNodes.stream().filter(n -> !nodes.contains(n)).toList();
            if (!v.getVariantKey().equals(control.getVariantKey())) {
                rowKind = updateComparisonCounter(counters, v.getVariantKey(), ctrlTrial, t, added, removed, rowKind);
            }
            outcomes.put(v.getVariantKey(), toCaseVariantOutcome(v.getVariantKey(), t, nodes, added, removed));
        }
        return new CaseComparisonRow(caseKey, title, rowKind, outcomes);
    }

    private static String updateComparisonCounter(
            Map<String, int[]> counters,
            String variantKey,
            EvalTrialEntity ctrlTrial,
            EvalTrialEntity treatTrial,
            List<String> added,
            List<String> removed,
            String currentKind) {
        int[] c = counters.computeIfAbsent(variantKey, k -> new int[3]);
        boolean ctrlPass = ctrlTrial != null && Boolean.TRUE.equals(ctrlTrial.getFinalPassed());
        boolean treatPass = Boolean.TRUE.equals(treatTrial.getFinalPassed());
        if (!ctrlPass && treatPass) {
            c[0]++;
            return "improved";
        }
        if (ctrlPass && !treatPass) {
            c[1]++;
            return "regressed";
        }
        c[2]++;
        boolean diverged = !added.isEmpty() || !removed.isEmpty();
        return diverged && "unchanged".equals(currentKind) ? "diverged" : currentKind;
    }

    private static CaseVariantOutcome toCaseVariantOutcome(
            String variantKey, EvalTrialEntity t, List<String> nodes, List<String> added, List<String> removed) {
        return new CaseVariantOutcome(
                variantKey,
                t.getId(),
                t.getStatus() == null ? null : t.getStatus().value(),
                t.getFinalPassed(),
                t.getAutoScore() == null ? null : t.getAutoScore().doubleValue(),
                t.getLatencyMs(),
                t.getSuperstepCount() == null ? 0.0 : t.getSuperstepCount().doubleValue(),
                t.getInputTokens(),
                t.getOutputTokens(),
                t.getTotalCostUsd(),
                nodes,
                added,
                removed,
                t.getBranchId(),
                t.getThreadId(),
                t.getHeadCheckpointId());
    }

    private static List<VariantDelta> buildVariantDeltas(
            List<VariantSummary> summaries, String controlKey, Map<String, int[]> counters) {
        VariantSummary ctrlSummary = summaries.stream()
                .filter(v -> v.variantKey().equals(controlKey))
                .findFirst()
                .orElse(summaries.getFirst());
        List<VariantDelta> deltas = new ArrayList<>();
        for (VariantSummary vs : summaries) {
            if (vs.variantKey().equals(ctrlSummary.variantKey())) {
                continue;
            }
            int[] c = counters.getOrDefault(vs.variantKey(), new int[3]);
            deltas.add(new VariantDelta(
                    vs.variantKey(),
                    round4(vs.passRate() - ctrlSummary.passRate()),
                    round4(vs.meanScore() - ctrlSummary.meanScore()),
                    vs.p50LatencyMs() - ctrlSummary.p50LatencyMs(),
                    round4(vs.avgSupersteps() - ctrlSummary.avgSupersteps()),
                    vs.totalCostUsd().subtract(ctrlSummary.totalCostUsd()),
                    c[0],
                    c[1],
                    c[2]));
        }
        return deltas;
    }

    private static EvalExperimentStatus resolveExperimentStatus(
            int total, int completed, int failed, int cancelled, int running) {
        if (completed == total) {
            return EvalExperimentStatus.COMPLETED;
        }
        if (failed == total) {
            return EvalExperimentStatus.FAILED;
        }
        if (cancelled == total) {
            return EvalExperimentStatus.CANCELLED;
        }
        if (completed + failed + cancelled == total) {
            return EvalExperimentStatus.PARTIAL_FAILED;
        }
        boolean anyActive = running > 0 || completed > 0 || failed > 0;
        return anyActive ? EvalExperimentStatus.RUNNING : EvalExperimentStatus.QUEUED;
    }

    private static Map<String, Object> toSummaryDiffMap(ExperimentSummaryDiff diff) {
        if (diff == null || diff.controlVariantKey() == null) {
            return Map.of();
        }
        List<Map<String, Object>> variantMaps = diff.variants() == null
                ? List.of()
                : diff.variants().stream()
                        .map(v -> {
                            Map<String, Object> item = new LinkedHashMap<>();
                            item.put("variant_key", v.variantKey());
                            item.put("pass_rate_delta", v.passRateDelta());
                            item.put("mean_score_delta", v.meanScoreDelta());
                            item.put("avg_supersteps_delta", v.avgSuperstepsDelta());
                            item.put("cost_delta_usd", v.costDeltaUsd());
                            return item;
                        })
                        .toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("control_variant_key", diff.controlVariantKey());
        out.put("variants", variantMaps);
        return out;
    }

    private static List<String> safeNodes(EvalTrialEntity trial) {
        return trial == null || trial.getVisitedNodes() == null ? List.of() : trial.getVisitedNodes();
    }

    private static long percentile(List<Long> sorted, double p) {
        if (sorted.isEmpty()) {
            return 0L;
        }
        int idx = Math.min(sorted.size() - 1, Math.max(0, (int) Math.ceil(sorted.size() * p) - 1));
        return sorted.get(idx);
    }

    private static double round4(double v) {
        return BigDecimal.valueOf(v).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }
}
