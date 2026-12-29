package com.athena.eval.service;

import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.mapper.EvalDatasetMapper;
import com.athena.eval.mapper.EvalDatasetVersionMapper;
import com.athena.eval.mapper.EvalGraderResultMapper;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalRunMapper.EvalCostDailyRow;
import com.athena.eval.mapper.EvalRunMapper.EvalCostDatasetRow;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalModels.EvalCostDailyPoint;
import com.athena.eval.model.EvalModels.EvalCostDatasetBreakdown;
import com.athena.eval.model.EvalModels.EvalCostReportResponse;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** 评测成本统计报表与 CI 增强报告（JUnit XML / Markdown PR 摘要）生成服务。 */
@Service
public class EvalReportService {

    private final EvalRunService evalRunService;
    private final EvalDatasetMapper datasetMapper;
    private final EvalDatasetVersionMapper versionMapper;
    private final EvalRunMapper evalRunMapper;
    private final EvalTrialMapper evalTrialMapper;
    private final EvalGraderResultMapper graderResultMapper;
    private final Clock clock;

    @Autowired
    public EvalReportService(
            EvalRunService evalRunService,
            EvalDatasetMapper datasetMapper,
            EvalDatasetVersionMapper versionMapper,
            EvalRunMapper evalRunMapper,
            EvalTrialMapper evalTrialMapper,
            EvalVersionCaseMapper versionCaseMapper,
            EvalGraderResultMapper graderResultMapper,
            Clock clock) {
        this.evalRunService = evalRunService;
        this.datasetMapper = datasetMapper;
        this.versionMapper = versionMapper;
        this.evalRunMapper = evalRunMapper;
        this.evalTrialMapper = evalTrialMapper;
        this.graderResultMapper = graderResultMapper;
        this.clock = clock;
    }

    public EvalCostReportResponse getCostReport(AuthContext actor, String datasetId, int days) {
        EvalAuthHelper.requireSuperAdmin(actor);
        if (days < 1 || days > 365) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_report_days_invalid");
        }
        String normalizedDatasetId =
                datasetId != null && !datasetId.isBlank() ? datasetId.trim() : null;
        Instant since = clock.instant().minus(days, ChronoUnit.DAYS);
        List<EvalCostDailyRow> dailyRows =
                evalRunMapper.selectCostDaily(since, normalizedDatasetId);
        List<EvalCostDailyPoint> daily = buildDailyPoints(dailyRows);
        List<EvalCostDatasetBreakdown> byDataset =
                buildDatasetBreakdown(
                        evalRunMapper.selectCostByDataset(since, normalizedDatasetId));

        long totalRunCount = 0L;
        long totalTrialCount = 0L;
        long totalInputTokens = 0L;
        long totalOutputTokens = 0L;
        BigDecimal totalCostUsd = BigDecimal.ZERO;
        for (EvalCostDailyRow row : dailyRows) {
            totalRunCount += row.runCount();
            totalTrialCount += row.trialCount();
            totalInputTokens += row.inputTokens();
            totalOutputTokens += row.outputTokens();
            totalCostUsd = totalCostUsd.add(row.totalCostUsd());
        }

        int runCount = Math.toIntExact(totalRunCount);
        int trialCount = Math.toIntExact(totalTrialCount);
        long totalTokens = totalInputTokens + totalOutputTokens;
        BigDecimal scaledTotalCost = totalCostUsd.setScale(6, RoundingMode.HALF_UP);
        BigDecimal avgCostPerRun =
                runCount > 0
                        ? scaledTotalCost.divide(
                                BigDecimal.valueOf(runCount), 6, RoundingMode.HALF_UP)
                        : BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP);
        double avgTokensPerTrial = trialCount > 0 ? round2((double) totalTokens / trialCount) : 0.0;

        return new EvalCostReportResponse(
                days,
                normalizedDatasetId,
                runCount,
                trialCount,
                totalInputTokens,
                totalOutputTokens,
                totalTokens,
                scaledTotalCost,
                avgCostPerRun,
                avgTokensPerTrial,
                daily,
                byDataset);
    }

    public String generateJUnitXml(AuthContext actor, String runId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalRunEntity run = evalRunService.requireRun(runId);
        List<EvalTrialEntity> trials = loadTrials(run.getId());
        return renderJUnitXml(
                run,
                trials,
                evalRunService.loadVersionCaseMap(trials),
                loadGradersByTrial(trials),
                clock.instant());
    }

    public String generateMarkdownSummary(AuthContext actor, String runId, Double gatePassRate) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalRunEntity run = evalRunService.requireRun(runId);
        EvalDatasetEntity dataset =
                run.getDatasetId() != null ? datasetMapper.selectById(run.getDatasetId()) : null;
        EvalDatasetVersionEntity version =
                run.getDatasetVersionId() != null
                        ? versionMapper.selectById(run.getDatasetVersionId())
                        : null;
        List<EvalTrialEntity> trials = loadTrials(run.getId());
        return renderMarkdownSummary(
                run,
                dataset,
                version,
                trials,
                evalRunService.loadVersionCaseMap(trials),
                loadGradersByTrial(trials),
                gatePassRate);
    }

    private static List<EvalCostDailyPoint> buildDailyPoints(List<EvalCostDailyRow> rows) {
        List<EvalCostDailyPoint> daily = new ArrayList<>(rows.size());
        for (EvalCostDailyRow row : rows) {
            double passRate =
                    row.completedTrials() > 0
                            ? EvalRunService.round4(
                                    (double) row.passedTrials() / row.completedTrials())
                            : 0.0;
            daily.add(
                    new EvalCostDailyPoint(
                            row.bucketDate(),
                            Math.toIntExact(row.runCount()),
                            Math.toIntExact(row.trialCount()),
                            row.inputTokens(),
                            row.outputTokens(),
                            row.totalCostUsd().setScale(6, RoundingMode.HALF_UP),
                            passRate));
        }
        return daily;
    }

    private static List<EvalCostDatasetBreakdown> buildDatasetBreakdown(
            List<EvalCostDatasetRow> rows) {
        return rows.stream()
                .map(row ->
                        new EvalCostDatasetBreakdown(
                                row.datasetId(),
                                row.datasetName(),
                                Math.toIntExact(row.runCount()),
                                Math.toIntExact(row.trialCount()),
                                row.inputTokens(),
                                row.outputTokens(),
                                row.totalCostUsd().setScale(6, RoundingMode.HALF_UP)))
                .toList();
    }

    @SuppressWarnings("null")
    private List<EvalTrialEntity> loadTrials(String runId) {
        return evalTrialMapper.selectList(
                new LambdaQueryWrapper<EvalTrialEntity>()
                        .eq(EvalTrialEntity::getEvalRunId, runId)
                        .orderByAsc(EvalTrialEntity::getCreatedAt)
                        .orderByAsc(EvalTrialEntity::getId));
    }

    @SuppressWarnings("null")
    private Map<String, List<EvalGraderResultEntity>> loadGradersByTrial(
            List<EvalTrialEntity> trials) {
        Set<String> trialIds =
                trials.stream()
                        .map(EvalTrialEntity::getId)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toSet());
        if (trialIds.isEmpty()) {
            return Map.of();
        }
        List<EvalGraderResultEntity> rows =
                graderResultMapper.selectList(
                        new LambdaQueryWrapper<EvalGraderResultEntity>()
                                .in(EvalGraderResultEntity::getTrialId, trialIds)
                                .orderByAsc(EvalGraderResultEntity::getCreatedAt));
        return rows.stream().collect(Collectors.groupingBy(EvalGraderResultEntity::getTrialId));
    }

    private static double round2(double value) {
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private static String renderJUnitXml(
            EvalRunEntity run,
            List<EvalTrialEntity> trials,
            Map<String, EvalVersionCaseEntity> versionCaseMap,
            Map<String, List<EvalGraderResultEntity>> gradersByTrial,
            Instant fallbackTimestamp) {
        int tests = trials.size();
        int failures = 0;
        int errors = 0;
        int skipped = 0;
        long totalLatencyMs = 0L;

        StringBuilder casesXml = new StringBuilder();
        for (EvalTrialEntity t : trials) {
            totalLatencyMs += t.getLatencyMs() != null ? t.getLatencyMs() : 0L;
            int outcomeKind =
                    appendJUnitTestCase(
                            casesXml,
                            t,
                            versionCaseMap.get(t.getVersionCaseId()),
                            gradersByTrial.get(t.getId()));
            if (outcomeKind == 1) {
                skipped++;
            } else if (outcomeKind == 2) {
                errors++;
            } else if (outcomeKind == 3) {
                failures++;
            }
        }

        String totalTimeSec = formatSeconds(totalLatencyMs);
        String escapedName = escapeXml(run.getName());
        String timestamp =
                escapeXml(
                        run.getCreatedAt() != null
                                ? run.getCreatedAt().toString()
                                : fallbackTimestamp.toString());
        String suiteAttrs =
                """
                name="%s" tests="%d" failures="%d" errors="%d" skipped="%d" time="%s\"\
                """
                        .formatted(escapedName, tests, failures, errors, skipped, totalTimeSec);
        return """
        <?xml version="1.0" encoding="UTF-8"?>
        <testsuites %s>
          <testsuite %s timestamp="%s">
        %s  </testsuite>
        </testsuites>
        """
                .formatted(suiteAttrs, suiteAttrs, timestamp, casesXml);
    }

    private static int appendJUnitTestCase(
            StringBuilder casesXml,
            EvalTrialEntity t,
            EvalVersionCaseEntity vc,
            List<EvalGraderResultEntity> results) {
        String caseKey = vc != null ? vc.getCaseKey() : t.getDraftCaseId();
        String testName = caseKey + " #" + t.getTrialIndex();
        long latencyMs = t.getLatencyMs() != null ? t.getLatencyMs() : 0L;

        int kind = 0;
        String body = "";
        if (t.getStatus() == EvalTrialStatus.CANCELLED) {
            kind = 1;
            body = "<skipped message=\"Trial cancelled\"/>";
        } else if (t.getStatus() == EvalTrialStatus.FAILED
                || t.getStatus() == EvalTrialStatus.TIMEOUT) {
            kind = 2;
            String statusStr = t.getStatus().value();
            String errMsg =
                    t.getErrorMessage() != null && !t.getErrorMessage().isBlank()
                            ? t.getErrorMessage()
                            : statusStr;
            body =
                    """
                    <error type="%s" message="%s">%s</error>\
                    """
                            .formatted(
                                    escapeXml(statusStr),
                                    escapeXml(errMsg),
                                    escapeXml(buildGraderDetails(results)));
        } else if (!Boolean.TRUE.equals(t.getFinalPassed())) {
            kind = 3;
            String summaryMsg =
                    "auto_score="
                            + (t.getAutoScore() != null ? t.getAutoScore() : "N/A")
                            + ", final_passed=false";
            body =
                    """
                    <failure type="assertion_failed" message="%s">%s</failure>\
                    """
                            .formatted(
                                    escapeXml(summaryMsg), escapeXml(buildGraderDetails(results)));
        }
        casesXml.append(
                """
                    <testcase classname="%s" name="%s" time="%s">%s</testcase>
                """
                        .formatted(
                                escapeXml(caseKey),
                                escapeXml(testName),
                                formatSeconds(latencyMs),
                                body));
        return kind;
    }

    private static String renderMarkdownSummary(
            EvalRunEntity run,
            EvalDatasetEntity dataset,
            EvalDatasetVersionEntity version,
            List<EvalTrialEntity> trials,
            Map<String, EvalVersionCaseEntity> versionCaseMap,
            Map<String, List<EvalGraderResultEntity>> gradersByTrial,
            Double gatePassRate) {
        RunSummaryMetrics m =
                run.getSummaryMetrics() != null ? run.getSummaryMetrics() : RunSummaryMetrics.EMPTY;
        StringBuilder md = new StringBuilder();
        appendMarkdownHeader(md, run, dataset, version, m, gatePassRate);
        appendMarkdownMetricsTable(md, m);
        appendMarkdownFailedTrials(md, trials, versionCaseMap, gradersByTrial);
        return md.toString();
    }

    private static void appendMarkdownHeader(
            StringBuilder md,
            EvalRunEntity run,
            EvalDatasetEntity dataset,
            EvalDatasetVersionEntity version,
            RunSummaryMetrics m,
            Double gatePassRate) {
        double passRate = m.passRate() != null ? m.passRate() : 0.0;
        String datasetLabel =
                (dataset != null ? dataset.getName() : run.getDatasetId())
                        + (version != null ? " (v" + version.getVersionNo() + ")" : "");
        String statusStr = run.getStatus() != null ? run.getStatus().value() : null;
        md.append(
                """
                ## Athena Eval Summary: %s

                - **Run ID**: `%s`
                - **Dataset**: %s
                - **Status**: `%s`
                """
                        .formatted(run.getName(), run.getId(), datasetLabel, statusStr));
        if (run.getGitCommit() != null && !run.getGitCommit().isBlank()) {
            md.append("- **Git Commit**: `").append(run.getGitCommit()).append("`\n");
        }
        if (gatePassRate != null) {
            boolean gatePassed =
                    run.getStatus() == EvalRunStatus.COMPLETED
                            && (m.errorTrials() != null ? m.errorTrials() : 0) == 0
                            && passRate >= gatePassRate;
            md.append(
                    "- **CI Gate (threshold %s)**: %s\n"
                            .formatted(formatPct(gatePassRate), gatePassed ? "PASSED" : "FAILED"));
        }
    }

    private static void appendMarkdownMetricsTable(StringBuilder md, RunSummaryMetrics m) {
        double passRate = m.passRate() != null ? m.passRate() : 0.0;
        double passAtK = m.casePassAtK() != null ? m.casePassAtK() : 0.0;
        double passPowK = m.casePassPowK() != null ? m.casePassPowK() : 0.0;
        double meanScore = m.meanScore() != null ? m.meanScore() : 0.0;
        long p50 = m.p50LatencyMs() != null ? m.p50LatencyMs() : 0L;
        long p95 = m.p95LatencyMs() != null ? m.p95LatencyMs() : 0L;
        long totalTokens =
                (m.totalInputTokens() != null ? m.totalInputTokens() : 0L)
                        + (m.totalOutputTokens() != null ? m.totalOutputTokens() : 0L);
        BigDecimal totalCost = m.totalCostUsd() != null ? m.totalCostUsd() : BigDecimal.ZERO;
        int humanReviewed = m.humanReviewedCount() != null ? m.humanReviewedCount() : 0;
        String agreement =
                m.judgeHumanAgreementRate() != null ? formatPct(m.judgeHumanAgreementRate()) : "—";

        md.append(
                """

                ### Metrics

                | Metric | Value |
                | --- | --- |
                | Pass Rate | %s (%d/%d) |
                | pass@k / pass^k | %s / %s |
                | Mean Score | %s |
                | Latency (P50 / P95) | %d ms / %d ms |
                | Total Tokens | %d |
                | Estimated Cost (USD) | $%s |
                | Human Reviewed / Judge Agreement | %d / %s |

                """
                        .formatted(
                                formatPct(passRate),
                                m.passedTrials() != null ? m.passedTrials() : 0,
                                m.totalTrials() != null ? m.totalTrials() : 0,
                                formatPct(passAtK),
                                formatPct(passPowK),
                                String.format(Locale.US, "%.4f", meanScore),
                                p50,
                                p95,
                                totalTokens,
                                totalCost.setScale(4, RoundingMode.HALF_UP),
                                humanReviewed,
                                agreement));
    }

    private static void appendMarkdownFailedTrials(
            StringBuilder md,
            List<EvalTrialEntity> trials,
            Map<String, EvalVersionCaseEntity> versionCaseMap,
            Map<String, List<EvalGraderResultEntity>> gradersByTrial) {
        List<EvalTrialEntity> failedTrials =
                trials.stream()
                        .filter(t ->
                                !Boolean.TRUE.equals(t.getFinalPassed())
                                        || t.getStatus() == EvalTrialStatus.FAILED
                                        || t.getStatus() == EvalTrialStatus.TIMEOUT)
                        .toList();
        md.append("### Failed / Error Trials (").append(failedTrials.size()).append(")\n\n");
        if (failedTrials.isEmpty()) {
            md.append("All trials passed.\n");
            return;
        }
        md.append(
                """
                | Case Key | Trial # | Status | Auto Score | Human Override | Reason |
                | --- | --- | --- | --- | --- | --- |
                """);
        for (EvalTrialEntity t : failedTrials) {
            EvalVersionCaseEntity vc = versionCaseMap.get(t.getVersionCaseId());
            String caseKey = vc != null ? vc.getCaseKey() : t.getDraftCaseId();
            String reason = resolveFailureReason(t, gradersByTrial.get(t.getId()));
            md.append(
                    "| `%s` | #%s | %s | %s | %s | %s |\n"
                            .formatted(
                                    escapeMdCell(caseKey),
                                    t.getTrialIndex(),
                                    t.getStatus() != null ? t.getStatus().value() : null,
                                    t.getAutoScore() != null ? t.getAutoScore() : "—",
                                    formatHumanOverride(t),
                                    escapeMdCell(reason)));
        }
    }

    private static String formatHumanOverride(EvalTrialEntity t) {
        if (t.getHumanOverridePassed() == null) {
            return "—";
        }
        Object score = t.getHumanOverrideScore() != null ? t.getHumanOverrideScore() : "—";
        return t.getHumanOverridePassed() + " (" + score + ")";
    }

    private static String buildGraderDetails(List<EvalGraderResultEntity> results) {
        if (results == null || results.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (EvalGraderResultEntity r : results) {
            if (Boolean.TRUE.equals(r.getPassed())) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append('[')
                    .append(r.getGraderType() != null ? r.getGraderType().value() : null)
                    .append("] ")
                    .append(r.getGraderName())
                    .append(" (")
                    .append(r.getScore())
                    .append('/')
                    .append(r.getMaxScore())
                    .append(')');
            if (r.getReasoning() != null && !r.getReasoning().isBlank()) {
                sb.append(": ").append(r.getReasoning());
            }
        }
        return sb.toString();
    }

    private static String resolveFailureReason(
            EvalTrialEntity t, List<EvalGraderResultEntity> results) {
        if (t.getErrorMessage() != null && !t.getErrorMessage().isBlank()) {
            return t.getErrorMessage();
        }
        if (results != null) {
            for (EvalGraderResultEntity r : results) {
                if (!Boolean.TRUE.equals(r.getPassed())) {
                    if (r.getReasoning() != null && !r.getReasoning().isBlank()) {
                        return r.getGraderName() + ": " + r.getReasoning();
                    }
                    return r.getGraderName() + " failed";
                }
            }
        }
        return "Assertion failed";
    }

    private static String escapeXml(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') {
                continue;
            }
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&apos;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String escapeMdCell(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("|", "\\|").replace('\n', ' ').replace('\r', ' ');
    }

    private static String formatSeconds(long ms) {
        return String.format(Locale.US, "%.3f", Math.max(0L, ms) / 1000.0);
    }

    private static String formatPct(double value) {
        return String.format(Locale.US, "%.1f%%", value * 100.0);
    }
}
