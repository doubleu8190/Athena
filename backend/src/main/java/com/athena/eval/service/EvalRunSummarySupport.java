package com.athena.eval.service;

import com.athena.common.Ids;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.model.EvalModels.CaseComparison;
import com.athena.eval.model.EvalModels.CaseMetrics;
import com.athena.eval.model.EvalModels.EvalRunCreateRequest;
import com.athena.eval.model.EvalModels.HumanReviewRequest;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.eval.model.EvalTrialModels.TrajectorySummary;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;

/**
 * 评测运行汇总指标计算、预算校验与基线对比辅助类。
 */
final class EvalRunSummarySupport {

    private EvalRunSummarySupport() {
    }

    static void validateBudget(BudgetConfig budget) {
        if (budget == null) {
            return;
        }
        if (hasNegativeBudgetValue(budget) || hasNonPositiveLimit(budget)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_budget_invalid");
        }
        if (budget.maxCostUsd() != null
                && (budget.inputCostPerMillionTokens() == null
                        || budget.outputCostPerMillionTokens() == null)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "eval_budget_token_rates_required");
        }
    }

    private static boolean hasNegativeBudgetValue(BudgetConfig budget) {
        return (budget.maxTokens() != null && budget.maxTokens() < 0)
                || (budget.maxCostUsd() != null && budget.maxCostUsd().signum() < 0)
                || (budget.inputCostPerMillionTokens() != null
                        && budget.inputCostPerMillionTokens().signum() < 0)
                || (budget.outputCostPerMillionTokens() != null
                        && budget.outputCostPerMillionTokens().signum() < 0);
    }

    private static boolean hasNonPositiveLimit(BudgetConfig budget) {
        return (budget.trialTimeoutSeconds() != null && budget.trialTimeoutSeconds() <= 0)
                || (budget.gradingTimeoutSeconds() != null && budget.gradingTimeoutSeconds() <= 0)
                || (budget.maxTurns() != null && budget.maxTurns() <= 0)
                || (budget.maxToolCalls() != null && budget.maxToolCalls() <= 0);
    }

    static RunSummaryMetrics computeAndApplySummary(
            EvalRunEntity run,
            List<EvalTrialEntity> trials,
            EvalTrialMapper evalTrialMapper,
            Instant now) {
        TrialAccumulator acc = accumulateTrials(trials);
        applyBudgetGuard(run, acc, evalTrialMapper, now);
        RunSummaryMetrics summary = buildSummaryMetrics(acc);
        updateRunLifecycle(run, acc, summary, now);
        return summary;
    }

    private static TrialAccumulator accumulateTrials(List<EvalTrialEntity> trials) {
        TrialAccumulator acc = new TrialAccumulator(trials.size());
        for (EvalTrialEntity t : trials) {
            acc.record(t);
        }
        return acc;
    }

    private static void applyBudgetGuard(
            EvalRunEntity run,
            TrialAccumulator acc,
            EvalTrialMapper evalTrialMapper,
            Instant now) {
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
        double passRate = acc.completedTrials > 0 ? (double) acc.passedTrials / acc.completedTrials : 0.0;
        double passAtKRate = caseCount > 0 ? (double) casePassAtK / caseCount : 0.0;
        double passPowKRate = caseCount > 0 ? (double) casePassPowK / caseCount : 0.0;
        double meanScore = acc.scores.isEmpty()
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
                acc.totalCost);
    }

    private static void updateRunLifecycle(
            EvalRunEntity run,
            TrialAccumulator acc,
            RunSummaryMetrics summary,
            Instant now) {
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

    static List<CaseComparison> compareCaseMetrics(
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
    static Map<String, CaseMetrics> buildCaseMetrics(
            List<EvalTrialEntity> trials, Map<String, EvalVersionCaseEntity> versions) {
        Map<String, CaseMetrics> metrics = new LinkedHashMap<>();
        Map<String, List<EvalTrialEntity>> grouped = trials.stream()
                .collect(Collectors.groupingBy(EvalTrialEntity::getDraftCaseId));
        for (var entry : grouped.entrySet()) {
            List<EvalTrialEntity> samples = entry.getValue();
            EvalVersionCaseEntity version = versions.get(samples.getFirst().getVersionCaseId());
            long passed = samples.stream().filter(t -> Boolean.TRUE.equals(t.getFinalPassed())).count();
            double score = samples.stream()
                    .map(EvalTrialEntity::getAutoScore)
                    .filter(Objects::nonNull)
                    .mapToDouble(BigDecimal::doubleValue)
                    .average()
                    .orElse(0);
            double latency = samples.stream()
                    .map(EvalTrialEntity::getLatencyMs)
                    .filter(Objects::nonNull)
                    .mapToLong(Long::longValue)
                    .average()
                    .orElse(0);
            long tokens = samples.stream()
                    .mapToLong(
                            t -> Objects.requireNonNullElse(t.getInputTokens(), 0)
                                    + (long) Objects.requireNonNullElse(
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

    static int validateCreateRequest(EvalRunCreateRequest request) {
        if (request == null || request.datasetId() == null || request.datasetId().isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_run_dataset_required");
        }
        int trialsPerCase = request.trialsPerCase() != null ? request.trialsPerCase() : 1;
        if (trialsPerCase < 1 || trialsPerCase > 10) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_run_trials_invalid");
        }
        return trialsPerCase;
    }

    static List<EvalTrialEntity> buildInitialTrials(
            String runId,
            List<EvalVersionCaseEntity> versionCases,
            int trialsPerCase,
            Instant now) {
        List<EvalTrialEntity> trials = new ArrayList<>(versionCases.size() * trialsPerCase);
        for (EvalVersionCaseEntity vc : versionCases) {
            for (int i = 1; i <= trialsPerCase; i++) {
                EvalTrialEntity trial = new EvalTrialEntity();
                trial.setId(Ids.newId("etrial"));
                trial.setEvalRunId(runId);
                trial.setDraftCaseId(vc.getDraftCaseId());
                trial.setVersionCaseId(vc.getId());
                trial.setTrialIndex(i);
                trial.setRunIds(List.of());
                trial.setStatus(EvalTrialStatus.PENDING);
                trial.setInputTokens(0);
                trial.setOutputTokens(0);
                trial.setTotalCostUsd(BigDecimal.ZERO);
                trial.setTrajectorySummary(TrajectorySummary.EMPTY);
                trial.setCreatedAt(now);
                trials.add(trial);
            }
        }
        return trials;
    }

    @SuppressWarnings("null")
    static LambdaQueryWrapper<EvalTrialEntity> buildTrialFilterWrapper(
            String runId, EvalTrialStatus status, String reviewStatus, Boolean autoPassed) {
        LambdaQueryWrapper<EvalTrialEntity> wrapper = new LambdaQueryWrapper<EvalTrialEntity>()
                .eq(EvalTrialEntity::getEvalRunId, runId);
        if (status != null) {
            wrapper.eq(EvalTrialEntity::getStatus, status);
        }
        if (autoPassed != null) {
            wrapper.eq(EvalTrialEntity::getAutoPassed, autoPassed);
        }
        applyReviewStatusFilter(wrapper, reviewStatus);
        wrapper.orderByAsc(EvalTrialEntity::getCreatedAt).orderByAsc(EvalTrialEntity::getId);
        return wrapper;
    }

    @SuppressWarnings("null")
    private static void applyReviewStatusFilter(
            LambdaQueryWrapper<EvalTrialEntity> wrapper, String reviewStatus) {
        if (reviewStatus == null || reviewStatus.isBlank()) {
            return;
        }
        switch (reviewStatus.trim().toLowerCase()) {
            case "all" -> {
                // no additional filter
            }
            case "reviewed" -> wrapper.isNotNull(EvalTrialEntity::getHumanOverridePassed);
            case "unreviewed" -> wrapper.isNull(EvalTrialEntity::getHumanOverridePassed);
            case "disagreed" ->
                wrapper.isNotNull(EvalTrialEntity::getHumanOverridePassed)
                        .isNotNull(EvalTrialEntity::getAutoPassed)
                        .apply("human_override_passed <> auto_passed");
            case "borderline" ->
                wrapper.isNotNull(EvalTrialEntity::getAutoScore)
                        .ge(EvalTrialEntity::getAutoScore, new BigDecimal("0.4"))
                        .le(EvalTrialEntity::getAutoScore, new BigDecimal("0.7"));
            default ->
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "eval_trial_filter_invalid");
        }
    }

    static BigDecimal resolveReviewScore(HumanReviewRequest request) {
        if (request == null || request.passed() == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_human_review_invalid");
        }
        if (request.score() == null) {
            return Boolean.TRUE.equals(request.passed()) ? BigDecimal.ONE : BigDecimal.ZERO;
        }
        if (request.score().compareTo(BigDecimal.ZERO) < 0
                || request.score().compareTo(BigDecimal.ONE) > 0) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_human_review_invalid");
        }
        return request.score().setScale(4, RoundingMode.HALF_UP);
    }

    static String resolveReviewReasoning(HumanReviewRequest request) {
        String reasoning = request.reasoning() != null && !request.reasoning().isBlank()
                ? request.reasoning().trim()
                : null;
        if (reasoning != null && reasoning.length() > 4000) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_human_review_invalid");
        }
        return reasoning;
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

    private static double round4(double value) {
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
            BigDecimal effectiveScore = t.getHumanOverrideScore() != null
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
