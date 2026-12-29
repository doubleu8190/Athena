package com.athena.eval.service;

import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalModels.CaseComparison;
import com.athena.eval.model.EvalModels.CaseMetrics;
import com.athena.eval.model.EvalModels.RunComparison;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

@Service
public class EvalRunComparisonService {

    private final EvalTrialMapper evalTrialMapper;
    private final EvalVersionCaseMapper versionCaseMapper;

    @Autowired
    public EvalRunComparisonService(
            EvalTrialMapper evalTrialMapper, EvalVersionCaseMapper versionCaseMapper) {
        this.evalTrialMapper = evalTrialMapper;
        this.versionCaseMapper = versionCaseMapper;
    }

    public RunComparison compareRuns(String runId, String baselineId) {
        Map<String, CaseMetrics> current = loadCaseMetrics(runId);
        Map<String, CaseMetrics> previous = loadCaseMetrics(baselineId);
        List<CaseComparison> cases = compareCaseMetrics(current, previous);
        return new RunComparison(runId, baselineId, cases);
    }

    public RunSummaryMetrics computeAndApplySummary(
            EvalRunEntity run, List<EvalTrialEntity> trials, Instant now) {
        TrialAccumulator acc = new TrialAccumulator(trials.size());
        for (EvalTrialEntity t : trials) {
            acc.record(t);
        }
        applyBudgetGuard(run, acc, now);
        RunSummaryMetrics summary = buildSummaryMetrics(acc);
        updateRunLifecycle(run, acc, summary, now);
        return summary;
    }

    @SuppressWarnings("null")
    public Map<String, EvalVersionCaseEntity> loadVersionCaseMap(List<EvalTrialEntity> trials) {
        Set<String> ids =
                trials.stream()
                        .map(EvalTrialEntity::getVersionCaseId)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        return versionCaseMapper.selectByIds(ids).stream()
                .collect(Collectors.toMap(EvalVersionCaseEntity::getId, v -> v));
    }

    @SuppressWarnings("null")
    private Map<String, CaseMetrics> loadCaseMetrics(String runId) {
        List<EvalTrialEntity> trials =
                evalTrialMapper.selectList(
                        new LambdaQueryWrapper<EvalTrialEntity>()
                                .eq(EvalTrialEntity::getEvalRunId, runId));
        return buildCaseMetrics(trials, loadVersionCaseMap(trials));
    }

    private void applyBudgetGuard(EvalRunEntity run, TrialAccumulator acc, Instant now) {
        if (run.getStatus() != EvalRunStatus.QUEUED && run.getStatus() != EvalRunStatus.RUNNING) {
            return;
        }
        BudgetConfig budget = run.getBudgetConfig();
        if (!exceedsTokens(budget, acc.totalInputTokens + acc.totalOutputTokens)
                && !exceedsCost(budget, acc.totalCost)) {
            return;
        }
        int cancelled = evalTrialMapper.cancelPendingTrials(run.getId());
        acc.completedTrials += cancelled;
        acc.failedTrials += cancelled;
        run.setStatus(EvalRunStatus.BUDGET_EXCEEDED);
        run.setFinishedAt(now);
    }

    @SuppressWarnings("null")
    private static RunSummaryMetrics buildSummaryMetrics(TrialAccumulator acc) {
        int caseCount = acc.byCase.size();
        int casePassAtK = 0;
        int casePassPowK = 0;
        for (List<EvalTrialEntity> caseTrials : acc.byCase.values()) {
            if (caseTrials.stream().anyMatch(t -> Boolean.TRUE.equals(t.getFinalPassed()))) {
                casePassAtK++;
            }
            if (!caseTrials.isEmpty()
                    && caseTrials.stream().allMatch(t -> Boolean.TRUE.equals(t.getFinalPassed()))) {
                casePassPowK++;
            }
        }
        double passRate =
                acc.completedTrials > 0 ? (double) acc.passedTrials / acc.completedTrials : 0.0;
        double passAtKRate = caseCount > 0 ? (double) casePassAtK / caseCount : 0.0;
        double passPowKRate = caseCount > 0 ? (double) casePassPowK / caseCount : 0.0;
        double meanScore =
                acc.scores.isEmpty()
                        ? 0.0
                        : acc.scores.stream()
                                .mapToDouble(BigDecimal::doubleValue)
                                .average()
                                .orElse(0.0);

        Collections.sort(acc.latencies);
        return new RunSummaryMetrics(
                acc.totalTrials,
                acc.completedTrials,
                acc.passedTrials,
                acc.failedTrials,
                acc.errorTrials,
                round4(passRate),
                caseCount,
                round4(passAtKRate),
                round4(passPowKRate),
                round4(meanScore),
                percentile(acc.latencies, 0.50),
                percentile(acc.latencies, 0.95),
                acc.totalInputTokens,
                acc.totalOutputTokens,
                acc.totalCost,
                acc.humanReviewedCount,
                acc.agreementSamples > 0
                        ? round4((double) acc.agreementMatches / acc.agreementSamples)
                        : null);
    }

    private static void updateRunLifecycle(
            EvalRunEntity run, TrialAccumulator acc, RunSummaryMetrics summary, Instant now) {
        run.setSummaryMetrics(summary);
        run.setUpdatedAt(now);
        if (run.getStatus() == EvalRunStatus.CANCELLED
                || run.getStatus() == EvalRunStatus.BUDGET_EXCEEDED) {
            return;
        }
        if (acc.allTerminal) {
            run.setStatus(
                    acc.errorTrials > 0 && acc.errorTrials == acc.totalTrials
                            ? EvalRunStatus.FAILED
                            : EvalRunStatus.COMPLETED);
            if (run.getFinishedAt() == null) {
                run.setFinishedAt(now);
            }
        } else if (acc.anyStarted && run.getStatus() == EvalRunStatus.QUEUED) {
            run.setStatus(EvalRunStatus.RUNNING);
            if (run.getStartedAt() == null) {
                run.setStartedAt(now);
            }
        }
    }

    private static List<CaseComparison> compareCaseMetrics(
            Map<String, CaseMetrics> current, Map<String, CaseMetrics> previous) {
        var caseIds = new TreeSet<>(current.keySet());
        caseIds.addAll(previous.keySet());
        List<CaseComparison> cases = new ArrayList<>(caseIds.size());
        for (String caseId : caseIds) {
            CaseMetrics before = previous.get(caseId);
            CaseMetrics after = current.get(caseId);
            cases.add(new CaseComparison(caseId, classifyChange(before, after), before, after));
        }
        return cases;
    }

    private static String classifyChange(CaseMetrics before, CaseMetrics after) {
        if (before == null) {
            return "ADDED";
        }
        if (after == null) {
            return "REMOVED";
        }
        if (after.passRate() < before.passRate()) {
            return "REGRESSED";
        }
        if (after.passRate() > before.passRate()) {
            return "IMPROVED";
        }
        return after.passPowK() ? "PASSING" : "FAILING";
    }

    @SuppressWarnings("null")
    private static Map<String, CaseMetrics> buildCaseMetrics(
            List<EvalTrialEntity> trials, Map<String, EvalVersionCaseEntity> versions) {
        Map<String, CaseMetrics> metrics = new LinkedHashMap<>();
        Map<String, List<EvalTrialEntity>> grouped =
                trials.stream().collect(Collectors.groupingBy(EvalTrialEntity::getDraftCaseId));
        for (var entry : grouped.entrySet()) {
            List<EvalTrialEntity> samples = entry.getValue();
            EvalVersionCaseEntity version = versions.get(samples.getFirst().getVersionCaseId());
            long passed =
                    samples.stream().filter(t -> Boolean.TRUE.equals(t.getFinalPassed())).count();
            double score =
                    samples.stream()
                            .map(EvalTrialEntity::getAutoScore)
                            .filter(Objects::nonNull)
                            .mapToDouble(BigDecimal::doubleValue)
                            .average()
                            .orElse(0);
            double latency =
                    samples.stream()
                            .map(EvalTrialEntity::getLatencyMs)
                            .filter(Objects::nonNull)
                            .mapToLong(Long::longValue)
                            .average()
                            .orElse(0);
            long tokens =
                    samples.stream()
                            .mapToLong(t ->
                                    Objects.requireNonNullElse(t.getInputTokens(), 0)
                                            + (long)
                                                    Objects.requireNonNullElse(
                                                            t.getOutputTokens(), 0))
                            .sum();
            String caseKey = version != null ? version.getCaseKey() : entry.getKey();
            String title = version != null ? version.getTitle() : "";
            metrics.put(
                    entry.getKey(),
                    new CaseMetrics(
                            caseKey,
                            title,
                            samples.size(),
                            (double) passed / samples.size(),
                            passed > 0,
                            passed == samples.size(),
                            round4(score),
                            Math.round(latency),
                            Math.round((double) tokens / samples.size())));
        }
        return metrics;
    }

    private static boolean exceedsTokens(BudgetConfig budget, long totalTokens) {
        return budget != null && budget.maxTokens() != null && totalTokens > budget.maxTokens();
    }

    private static boolean exceedsCost(BudgetConfig budget, BigDecimal totalCost) {
        return budget != null
                && budget.maxCostUsd() != null
                && totalCost.compareTo(budget.maxCostUsd()) > 0;
    }

    private static long percentile(List<Long> sorted, double p) {
        if (sorted.isEmpty()) {
            return 0L;
        }
        int idx = (int) Math.ceil(p * sorted.size()) - 1;
        idx = Math.max(0, Math.min(idx, sorted.size() - 1));
        return sorted.get(idx);
    }

    static double round4(double value) {
        return BigDecimal.valueOf(value).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }

    private static final class TrialAccumulator {
        final int totalTrials;
        int completedTrials;
        int passedTrials;
        int failedTrials;
        int errorTrials;
        long totalInputTokens;
        long totalOutputTokens;
        BigDecimal totalCost = BigDecimal.ZERO;
        final List<Long> latencies = new ArrayList<>();
        final List<BigDecimal> scores = new ArrayList<>();
        final Map<String, List<EvalTrialEntity>> byCase = new LinkedHashMap<>();
        int humanReviewedCount;
        int agreementSamples;
        int agreementMatches;
        boolean allTerminal;
        boolean anyStarted;

        TrialAccumulator(int totalTrials) {
            this.totalTrials = totalTrials;
            this.allTerminal = totalTrials > 0;
        }

        void record(EvalTrialEntity t) {
            byCase.computeIfAbsent(t.getDraftCaseId(), k -> new ArrayList<>()).add(t);
            if (t.getStatus() != EvalTrialStatus.PENDING) {
                anyStarted = true;
            }
            recordTerminalState(t);
            if (t.getLatencyMs() != null) {
                latencies.add(t.getLatencyMs());
            }
            BigDecimal effectiveScore =
                    t.getHumanOverrideScore() != null
                            ? t.getHumanOverrideScore()
                            : t.getAutoScore();
            if (effectiveScore != null) {
                scores.add(effectiveScore);
            }
            totalInputTokens += t.getInputTokens() != null ? t.getInputTokens() : 0;
            totalOutputTokens += t.getOutputTokens() != null ? t.getOutputTokens() : 0;
            if (t.getTotalCostUsd() != null) {
                totalCost = totalCost.add(t.getTotalCostUsd());
            }
            if (t.getHumanOverridePassed() != null) {
                humanReviewedCount++;
                if (t.getAutoPassed() != null) {
                    agreementSamples++;
                    if (Objects.equals(t.getHumanOverridePassed(), t.getAutoPassed())) {
                        agreementMatches++;
                    }
                }
            }
        }

        private void recordTerminalState(EvalTrialEntity t) {
            if (t.getStatus() == null || !t.getStatus().isTerminal()) {
                allTerminal = false;
                return;
            }
            completedTrials++;
            if (t.getStatus() == EvalTrialStatus.FAILED
                    || t.getStatus() == EvalTrialStatus.TIMEOUT) {
                errorTrials++;
            }
            if (Boolean.TRUE.equals(t.getFinalPassed())) {
                passedTrials++;
            } else {
                failedTrials++;
            }
        }
    }
}
