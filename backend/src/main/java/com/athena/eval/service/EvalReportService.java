package com.athena.eval.service;

import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.eval.mapper.EvalDatasetMapper;
import com.athena.eval.mapper.EvalDatasetVersionMapper;
import com.athena.eval.mapper.EvalGraderResultMapper;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalModels.EvalCostDailyPoint;
import com.athena.eval.model.EvalModels.EvalCostDatasetBreakdown;
import com.athena.eval.model.EvalModels.EvalCostReportResponse;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 评测成本统计报表与 CI 增强报告（JUnit XML / Markdown PR 摘要）生成服务。
 */
@Service
public class EvalReportService {

    private static final DateTimeFormatter UTC_DATE =
            DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC);

    private final EvalRunService evalRunService;
    private final EvalDatasetMapper datasetMapper;
    private final EvalDatasetVersionMapper versionMapper;
    private final EvalRunMapper evalRunMapper;
    private final EvalTrialMapper evalTrialMapper;
    private final EvalVersionCaseMapper versionCaseMapper;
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
        this.versionCaseMapper = versionCaseMapper;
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

        LambdaQueryWrapper<EvalRunEntity> wrapper =
                new LambdaQueryWrapper<EvalRunEntity>().ge(EvalRunEntity::getCreatedAt, since);
        if (normalizedDatasetId != null) {
            wrapper.eq(EvalRunEntity::getDatasetId, normalizedDatasetId);
        }
        wrapper.orderByAsc(EvalRunEntity::getCreatedAt);
        List<EvalRunEntity> runs = evalRunMapper.selectList(wrapper);

        Set<String> datasetIds =
                runs.stream()
                        .map(EvalRunEntity::getDatasetId)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toSet());
        Map<String, String> datasetNames = new LinkedHashMap<>();
        if (!datasetIds.isEmpty()) {
            List<EvalDatasetEntity> datasets = datasetMapper.selectBatchIds(datasetIds);
            if (datasets != null) {
                for (EvalDatasetEntity ds : datasets) {
                    datasetNames.put(ds.getId(), ds.getName());
                }
            }
        }

        int totalTrials = 0;
        long totalInputTokens = 0L;
        long totalOutputTokens = 0L;
        BigDecimal totalCost = BigDecimal.ZERO;

        Map<String, DailyAccumulator> dailyMap = new TreeMap<>();
        Map<String, DatasetAccumulator> datasetMap = new LinkedHashMap<>();

        for (EvalRunEntity run : runs) {
            RunSummaryMetrics m =
                    run.getSummaryMetrics() != null ? run.getSummaryMetrics() : RunSummaryMetrics.EMPTY;
            int runTrials = m.totalTrials() != null ? m.totalTrials() : 0;
            int completedTrials = m.completedTrials() != null ? m.completedTrials() : 0;
            int passedTrials = m.passedTrials() != null ? m.passedTrials() : 0;
            long inTok = m.totalInputTokens() != null ? m.totalInputTokens() : 0L;
            long outTok = m.totalOutputTokens() != null ? m.totalOutputTokens() : 0L;
            BigDecimal runCost = m.totalCostUsd() != null ? m.totalCostUsd() : BigDecimal.ZERO;

            totalTrials += runTrials;
            totalInputTokens += inTok;
            totalOutputTokens += outTok;
            totalCost = totalCost.add(runCost);

            String dateKey =
                    run.getCreatedAt() != null
                            ? UTC_DATE.format(run.getCreatedAt())
                            : UTC_DATE.format(clock.instant());
            DailyAccumulator dAcc = dailyMap.computeIfAbsent(dateKey, k -> new DailyAccumulator());
            dAcc.runCount++;
            dAcc.trialCount += runTrials;
            dAcc.completedTrials += completedTrials;
            dAcc.passedTrials += passedTrials;
            dAcc.inputTokens += inTok;
            dAcc.outputTokens += outTok;
            dAcc.totalCost = dAcc.totalCost.add(runCost);

            String dsId = run.getDatasetId() != null ? run.getDatasetId() : "unknown";
            DatasetAccumulator dsAcc =
                    datasetMap.computeIfAbsent(
                            dsId,
                            k ->
                                    new DatasetAccumulator(
                                            dsId, datasetNames.getOrDefault(dsId, dsId)));
            dsAcc.runCount++;
            dsAcc.trialCount += runTrials;
            dsAcc.inputTokens += inTok;
            dsAcc.outputTokens += outTok;
            dsAcc.totalCost = dsAcc.totalCost.add(runCost);
        }

        List<EvalCostDailyPoint> daily = new ArrayList<>(dailyMap.size());
        for (Map.Entry<String, DailyAccumulator> entry : dailyMap.entrySet()) {
            DailyAccumulator acc = entry.getValue();
            double passRate =
                    acc.completedTrials > 0
                            ? round4((double) acc.passedTrials / acc.completedTrials)
                            : 0.0;
            daily.add(
                    new EvalCostDailyPoint(
                            entry.getKey(),
                            acc.runCount,
                            acc.trialCount,
                            acc.inputTokens,
                            acc.outputTokens,
                            acc.totalCost.setScale(6, RoundingMode.HALF_UP),
                            passRate));
        }

        List<EvalCostDatasetBreakdown> byDataset =
                datasetMap.values().stream()
                        .sorted(
                                Comparator.comparing((DatasetAccumulator a) -> a.totalCost)
                                        .reversed()
                                        .thenComparing(
                                                (DatasetAccumulator a) ->
                                                        a.inputTokens + a.outputTokens,
                                                Comparator.reverseOrder()))
                        .map(
                                a ->
                                        new EvalCostDatasetBreakdown(
                                                a.datasetId,
                                                a.datasetName,
                                                a.runCount,
                                                a.trialCount,
                                                a.inputTokens,
                                                a.outputTokens,
                                                a.totalCost.setScale(6, RoundingMode.HALF_UP)))
                        .toList();

        int runCount = runs.size();
        long totalTokens = totalInputTokens + totalOutputTokens;
        BigDecimal scaledTotalCost = totalCost.setScale(6, RoundingMode.HALF_UP);
        BigDecimal avgCostPerRun =
                runCount > 0
                        ? scaledTotalCost.divide(
                                BigDecimal.valueOf(runCount), 6, RoundingMode.HALF_UP)
                        : BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP);
        double avgTokensPerTrial =
                totalTrials > 0 ? round2((double) totalTokens / totalTrials) : 0.0;

        return new EvalCostReportResponse(
                days,
                normalizedDatasetId,
                runCount,
                totalTrials,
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
        Map<String, EvalVersionCaseEntity> versionCaseMap = loadVersionCaseMap(trials);
        Map<String, List<EvalGraderResultEntity>> gradersByTrial = loadGradersByTrial(trials);

        int tests = trials.size();
        int failures = 0;
        int errors = 0;
        int skipped = 0;
        long totalLatencyMs = 0L;

        StringBuilder casesXml = new StringBuilder();
        for (EvalTrialEntity t : trials) {
            EvalVersionCaseEntity vc = versionCaseMap.get(t.getVersionCaseId());
            String caseKey = vc != null ? vc.getCaseKey() : t.getDraftCaseId();
            String testName = caseKey + " #" + t.getTrialIndex();
            long latencyMs = t.getLatencyMs() != null ? t.getLatencyMs() : 0L;
            totalLatencyMs += latencyMs;
            String timeSec = formatSeconds(latencyMs);

            casesXml.append("    <testcase classname=\"")
                    .append(escapeXml(caseKey))
                    .append("\" name=\"")
                    .append(escapeXml(testName))
                    .append("\" time=\"")
                    .append(timeSec)
                    .append("\">");

            if (t.getStatus() == EvalTrialStatus.CANCELLED) {
                skipped++;
                casesXml.append("<skipped message=\"Trial cancelled\"/>");
            } else if (t.getStatus() == EvalTrialStatus.FAILED || t.getStatus() == EvalTrialStatus.TIMEOUT) {
                errors++;
                String statusStr = t.getStatus().value();
                String errMsg =
                        t.getErrorMessage() != null && !t.getErrorMessage().isBlank()
                                ? t.getErrorMessage()
                                : statusStr;
                casesXml.append("<error type=\"")
                        .append(escapeXml(statusStr))
                        .append("\" message=\"")
                        .append(escapeXml(errMsg))
                        .append("\">")
                        .append(escapeXml(buildGraderDetails(gradersByTrial.get(t.getId()))))
                        .append("</error>");
            } else if (!Boolean.TRUE.equals(t.getFinalPassed())) {
                failures++;
                List<EvalGraderResultEntity> results = gradersByTrial.get(t.getId());
                String summaryMsg =
                        "auto_score="
                                + (t.getAutoScore() != null ? t.getAutoScore() : "N/A")
                                + ", final_passed=false";
                casesXml.append("<failure type=\"assertion_failed\" message=\"")
                        .append(escapeXml(summaryMsg))
                        .append("\">")
                        .append(escapeXml(buildGraderDetails(results)))
                        .append("</failure>");
            }
            casesXml.append("</testcase>\n");
        }

        String totalTimeSec = formatSeconds(totalLatencyMs);
        String timestamp =
                run.getCreatedAt() != null
                        ? run.getCreatedAt().toString()
                        : clock.instant().toString();

        StringBuilder xml = new StringBuilder();
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        xml.append("<testsuites name=\"")
                .append(escapeXml(run.getName()))
                .append("\" tests=\"")
                .append(tests)
                .append("\" failures=\"")
                .append(failures)
                .append("\" errors=\"")
                .append(errors)
                .append("\" skipped=\"")
                .append(skipped)
                .append("\" time=\"")
                .append(totalTimeSec)
                .append("\">\n");
        xml.append("  <testsuite name=\"")
                .append(escapeXml(run.getName()))
                .append("\" tests=\"")
                .append(tests)
                .append("\" failures=\"")
                .append(failures)
                .append("\" errors=\"")
                .append(errors)
                .append("\" skipped=\"")
                .append(skipped)
                .append("\" time=\"")
                .append(totalTimeSec)
                .append("\" timestamp=\"")
                .append(escapeXml(timestamp))
                .append("\">\n");
        xml.append(casesXml);
        xml.append("  </testsuite>\n");
        xml.append("</testsuites>\n");
        return xml.toString();
    }

    public String generateMarkdownSummary(
            AuthContext actor, String runId, Double gatePassRate) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalRunEntity run = evalRunService.requireRun(runId);
        EvalDatasetEntity dataset =
                run.getDatasetId() != null ? datasetMapper.selectById(run.getDatasetId()) : null;
        EvalDatasetVersionEntity version =
                run.getDatasetVersionId() != null
                        ? versionMapper.selectById(run.getDatasetVersionId())
                        : null;

        List<EvalTrialEntity> trials = loadTrials(run.getId());
        Map<String, EvalVersionCaseEntity> versionCaseMap = loadVersionCaseMap(trials);
        Map<String, List<EvalGraderResultEntity>> gradersByTrial = loadGradersByTrial(trials);

        RunSummaryMetrics m =
                run.getSummaryMetrics() != null ? run.getSummaryMetrics() : RunSummaryMetrics.EMPTY;
        double passRate = m.passRate() != null ? m.passRate() : 0.0;
        double passAtK = m.casePassAtK() != null ? m.casePassAtK() : 0.0;
        double passPowK = m.casePassPowK() != null ? m.casePassPowK() : 0.0;
        double meanScore = m.meanScore() != null ? m.meanScore() : 0.0;
        long p50 = m.p50LatencyMs() != null ? m.p50LatencyMs() : 0L;
        long p95 = m.p95LatencyMs() != null ? m.p95LatencyMs() : 0L;
        long totalTokens = (m.totalInputTokens() != null ? m.totalInputTokens() : 0L)
                + (m.totalOutputTokens() != null ? m.totalOutputTokens() : 0L);
        BigDecimal totalCost = m.totalCostUsd() != null ? m.totalCostUsd() : BigDecimal.ZERO;
        int reviewedCount = 0;
        String agreementText = "—";

        StringBuilder md = new StringBuilder();
        md.append("## Athena Eval Summary: ").append(run.getName()).append("\n\n");
        md.append("- **Run ID**: `").append(run.getId()).append("`\n");
        md.append("- **Dataset**: ")
                .append(dataset != null ? dataset.getName() : run.getDatasetId())
                .append(version != null ? " (v" + version.getVersionNo() + ")" : "")
                .append("\n");
        md.append("- **Status**: `").append(run.getStatus() != null ? run.getStatus().value() : null).append("`\n");
        if (run.getGitCommit() != null && !run.getGitCommit().isBlank()) {
            md.append("- **Git Commit**: `").append(run.getGitCommit()).append("`\n");
        }
        if (gatePassRate != null) {
            boolean gatePassed =
                    run.getStatus() == EvalRunStatus.COMPLETED
                            && (m.errorTrials() != null ? m.errorTrials() : 0) == 0
                            && passRate >= gatePassRate;
            md.append("- **CI Gate (threshold ")
                    .append(formatPct(gatePassRate))
                    .append(")**: ")
                    .append(gatePassed ? "PASSED" : "FAILED")
                    .append("\n");
        }
        md.append("\n### Metrics\n\n");
        md.append("| Metric | Value |\n");
        md.append("| --- | --- |\n");
        md.append("| Pass Rate | ")
                .append(formatPct(passRate))
                .append(" (")
                .append(m.passedTrials() != null ? m.passedTrials() : 0)
                .append("/")
                .append(m.totalTrials() != null ? m.totalTrials() : 0)
                .append(") |\n");
        md.append("| pass@k / pass^k | ")
                .append(formatPct(passAtK))
                .append(" / ")
                .append(formatPct(passPowK))
                .append(" |\n");
        md.append("| Mean Score | ").append(String.format(Locale.US, "%.4f", meanScore)).append(" |\n");
        md.append("| Latency (P50 / P95) | ").append(p50).append(" ms / ").append(p95).append(" ms |\n");
        md.append("| Total Tokens | ").append(totalTokens).append(" |\n");
        md.append("| Estimated Cost (USD) | $")
                .append(totalCost.setScale(4, RoundingMode.HALF_UP))
                .append(" |\n");
        md.append("| Human Reviewed / Judge Agreement | ")
                .append(reviewedCount)
                .append(" / ")
                .append(agreementText)
                .append(" |\n\n");

        List<EvalTrialEntity> failedTrials =
                trials.stream()
                        .filter(
                                t ->
                                        !Boolean.TRUE.equals(t.getFinalPassed())
                                                || t.getStatus() == EvalTrialStatus.FAILED
                                                || t.getStatus() == EvalTrialStatus.TIMEOUT)
                        .toList();

        md.append("### Failed / Error Trials (").append(failedTrials.size()).append(")\n\n");
        if (failedTrials.isEmpty()) {
            md.append("All trials passed.\n");
        } else {
            md.append("| Case Key | Trial # | Status | Auto Score | Human Override | Reason |\n");
            md.append("| --- | --- | --- | --- | --- | --- |\n");
            for (EvalTrialEntity t : failedTrials) {
                EvalVersionCaseEntity vc = versionCaseMap.get(t.getVersionCaseId());
                String caseKey = vc != null ? vc.getCaseKey() : t.getDraftCaseId();
                String reason = resolveFailureReason(t, gradersByTrial.get(t.getId()));
                String humanCol =
                        t.getHumanOverridePassed() != null
                                ? t.getHumanOverridePassed()
                                        + " ("
                                        + (t.getHumanOverrideScore() != null
                                                ? t.getHumanOverrideScore()
                                                : "—")
                                        + ")"
                                : "—";
                md.append("| `")
                        .append(escapeMdCell(caseKey))
                        .append("` | #")
                        .append(t.getTrialIndex())
                        .append(" | ")
                        .append(t.getStatus() != null ? t.getStatus().value() : null)
                        .append(" | ")
                        .append(t.getAutoScore() != null ? t.getAutoScore() : "—")
                        .append(" | ")
                        .append(humanCol)
                        .append(" | ")
                        .append(escapeMdCell(reason))
                        .append(" |\n");
            }
        }
        return md.toString();
    }

    private List<EvalTrialEntity> loadTrials(String runId) {
        return evalTrialMapper.selectList(
                new LambdaQueryWrapper<EvalTrialEntity>()
                        .eq(EvalTrialEntity::getEvalRunId, runId)
                        .orderByAsc(EvalTrialEntity::getCreatedAt)
                        .orderByAsc(EvalTrialEntity::getId));
    }

    private Map<String, EvalVersionCaseEntity> loadVersionCaseMap(List<EvalTrialEntity> trials) {
        Set<String> ids =
                trials.stream()
                        .map(EvalTrialEntity::getVersionCaseId)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        return versionCaseMapper.selectBatchIds(ids).stream()
                .collect(Collectors.toMap(EvalVersionCaseEntity::getId, v -> v));
    }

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

    private static String buildGraderDetails(List<EvalGraderResultEntity> results) {
        if (results == null || results.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (EvalGraderResultEntity r : results) {
            if (!Boolean.TRUE.equals(r.getPassed())) {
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

    private static int intVal(Object v) {
        return v instanceof Number n ? n.intValue() : 0;
    }

    private static long longVal(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }

    private static double doubleVal(Object v) {
        return v instanceof Number n ? n.doubleValue() : 0.0;
    }

    private static BigDecimal decimalVal(Object v) {
        if (v instanceof BigDecimal bd) {
            return bd;
        }
        if (v instanceof Number n) {
            return BigDecimal.valueOf(n.doubleValue());
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                return new BigDecimal(s.trim());
            } catch (NumberFormatException ignored) {
                return BigDecimal.ZERO;
            }
        }
        return BigDecimal.ZERO;
    }

    private static double round4(double value) {
        return BigDecimal.valueOf(value).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }

    private static double round2(double value) {
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private static final class DailyAccumulator {
        int runCount;
        int trialCount;
        int completedTrials;
        int passedTrials;
        long inputTokens;
        long outputTokens;
        BigDecimal totalCost = BigDecimal.ZERO;
    }

    private static final class DatasetAccumulator {
        final String datasetId;
        final String datasetName;
        int runCount;
        int trialCount;
        long inputTokens;
        long outputTokens;
        BigDecimal totalCost = BigDecimal.ZERO;

        DatasetAccumulator(String datasetId, String datasetName) {
            this.datasetId = datasetId;
            this.datasetName = datasetName;
        }
    }
}
