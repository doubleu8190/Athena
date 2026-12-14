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
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 评测报告（JUnit XML / Markdown PR 摘要）渲染与格式化辅助类。
 */
final class EvalReportExportSupport {

    private EvalReportExportSupport() {
    }

    static String renderJUnitXml(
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
            long latencyMs = t.getLatencyMs() != null ? t.getLatencyMs() : 0L;
            totalLatencyMs += latencyMs;
            int outcomeKind = appendJUnitTestCase(
                    casesXml, t, versionCaseMap.get(t.getVersionCaseId()), gradersByTrial.get(t.getId()));
            if (outcomeKind == 1) {
                skipped++;
            } else if (outcomeKind == 2) {
                errors++;
            } else if (outcomeKind == 3) {
                failures++;
            }
        }

        String totalTimeSec = formatSeconds(totalLatencyMs);
        String timestamp = run.getCreatedAt() != null
                ? run.getCreatedAt().toString()
                : fallbackTimestamp.toString();

        StringBuilder xml = new StringBuilder();
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        appendSuiteHeader(xml, "<testsuites", run.getName(), tests, failures, errors, skipped, totalTimeSec);
        xml.append(">\n");
        appendSuiteHeader(xml, "  <testsuite", run.getName(), tests, failures, errors, skipped, totalTimeSec);
        xml.append(" timestamp=\"").append(escapeXml(timestamp)).append("\">\n");
        xml.append(casesXml);
        xml.append("  </testsuite>\n");
        xml.append("</testsuites>\n");
        return xml.toString();
    }

    private static int appendJUnitTestCase(
            StringBuilder casesXml,
            EvalTrialEntity t,
            EvalVersionCaseEntity vc,
            List<EvalGraderResultEntity> results) {
        String caseKey = vc != null ? vc.getCaseKey() : t.getDraftCaseId();
        String testName = caseKey + " #" + t.getTrialIndex();
        long latencyMs = t.getLatencyMs() != null ? t.getLatencyMs() : 0L;

        casesXml.append("    <testcase classname=\"")
                .append(escapeXml(caseKey))
                .append("\" name=\"")
                .append(escapeXml(testName))
                .append("\" time=\"")
                .append(formatSeconds(latencyMs))
                .append("\">");

        int kind = 0;
        if (t.getStatus() == EvalTrialStatus.CANCELLED) {
            kind = 1;
            casesXml.append("<skipped message=\"Trial cancelled\"/>");
        } else if (t.getStatus() == EvalTrialStatus.FAILED
                || t.getStatus() == EvalTrialStatus.TIMEOUT) {
            kind = 2;
            String statusStr = t.getStatus().value();
            String errMsg = t.getErrorMessage() != null && !t.getErrorMessage().isBlank()
                    ? t.getErrorMessage()
                    : statusStr;
            casesXml.append("<error type=\"")
                    .append(escapeXml(statusStr))
                    .append("\" message=\"")
                    .append(escapeXml(errMsg))
                    .append("\">")
                    .append(escapeXml(buildGraderDetails(results)))
                    .append("</error>");
        } else if (!Boolean.TRUE.equals(t.getFinalPassed())) {
            kind = 3;
            String summaryMsg = "auto_score="
                    + (t.getAutoScore() != null ? t.getAutoScore() : "N/A")
                    + ", final_passed=false";
            casesXml.append("<failure type=\"assertion_failed\" message=\"")
                    .append(escapeXml(summaryMsg))
                    .append("\">")
                    .append(escapeXml(buildGraderDetails(results)))
                    .append("</failure>");
        }
        casesXml.append("</testcase>\n");
        return kind;
    }

    private static void appendSuiteHeader(
            StringBuilder xml,
            String tagPrefix,
            String name,
            int tests,
            int failures,
            int errors,
            int skipped,
            String totalTimeSec) {
        xml.append(tagPrefix)
                .append(" name=\"")
                .append(escapeXml(name))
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
                .append("\"");
    }

    static String renderMarkdownSummary(
            EvalRunEntity run,
            EvalDatasetEntity dataset,
            EvalDatasetVersionEntity version,
            List<EvalTrialEntity> trials,
            Map<String, EvalVersionCaseEntity> versionCaseMap,
            Map<String, List<EvalGraderResultEntity>> gradersByTrial,
            Double gatePassRate) {
        RunSummaryMetrics m = run.getSummaryMetrics() != null ? run.getSummaryMetrics() : RunSummaryMetrics.EMPTY;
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
        md.append("## Athena Eval Summary: ").append(run.getName()).append("\n\n");
        md.append("- **Run ID**: `").append(run.getId()).append("`\n");
        md.append("- **Dataset**: ")
                .append(dataset != null ? dataset.getName() : run.getDatasetId())
                .append(version != null ? " (v" + version.getVersionNo() + ")" : "")
                .append("\n");
        md.append("- **Status**: `")
                .append(run.getStatus() != null ? run.getStatus().value() : null)
                .append("`\n");
        if (run.getGitCommit() != null && !run.getGitCommit().isBlank()) {
            md.append("- **Git Commit**: `").append(run.getGitCommit()).append("`\n");
        }
        if (gatePassRate != null) {
            boolean gatePassed = run.getStatus() == EvalRunStatus.COMPLETED
                    && (m.errorTrials() != null ? m.errorTrials() : 0) == 0
                    && passRate >= gatePassRate;
            md.append("- **CI Gate (threshold ")
                    .append(formatPct(gatePassRate))
                    .append(")**: ")
                    .append(gatePassed ? "PASSED" : "FAILED")
                    .append("\n");
        }
    }

    private static void appendMarkdownMetricsTable(StringBuilder md, RunSummaryMetrics m) {
        double passRate = m.passRate() != null ? m.passRate() : 0.0;
        double passAtK = m.casePassAtK() != null ? m.casePassAtK() : 0.0;
        double passPowK = m.casePassPowK() != null ? m.casePassPowK() : 0.0;
        double meanScore = m.meanScore() != null ? m.meanScore() : 0.0;
        long p50 = m.p50LatencyMs() != null ? m.p50LatencyMs() : 0L;
        long p95 = m.p95LatencyMs() != null ? m.p95LatencyMs() : 0L;
        long totalTokens = (m.totalInputTokens() != null ? m.totalInputTokens() : 0L)
                + (m.totalOutputTokens() != null ? m.totalOutputTokens() : 0L);
        BigDecimal totalCost = m.totalCostUsd() != null ? m.totalCostUsd() : BigDecimal.ZERO;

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
        md.append("| Mean Score | ")
                .append(String.format(Locale.US, "%.4f", meanScore))
                .append(" |\n");
        md.append("| Latency (P50 / P95) | ")
                .append(p50)
                .append(" ms / ")
                .append(p95)
                .append(" ms |\n");
        md.append("| Total Tokens | ").append(totalTokens).append(" |\n");
        md.append("| Estimated Cost (USD) | $")
                .append(totalCost.setScale(4, RoundingMode.HALF_UP))
                .append(" |\n");
        md.append("| Human Reviewed / Judge Agreement | 0 / — |\n\n");
    }

    private static void appendMarkdownFailedTrials(
            StringBuilder md,
            List<EvalTrialEntity> trials,
            Map<String, EvalVersionCaseEntity> versionCaseMap,
            Map<String, List<EvalGraderResultEntity>> gradersByTrial) {
        List<EvalTrialEntity> failedTrials = trials.stream()
                .filter(
                        t -> !Boolean.TRUE.equals(t.getFinalPassed())
                                || t.getStatus() == EvalTrialStatus.FAILED
                                || t.getStatus() == EvalTrialStatus.TIMEOUT)
                .toList();
        md.append("### Failed / Error Trials (").append(failedTrials.size()).append(")\n\n");
        if (failedTrials.isEmpty()) {
            md.append("All trials passed.\n");
            return;
        }
        md.append("| Case Key | Trial # | Status | Auto Score | Human Override | Reason |\n");
        md.append("| --- | --- | --- | --- | --- | --- |\n");
        for (EvalTrialEntity t : failedTrials) {
            appendFailedTrialRow(
                    md, t, versionCaseMap.get(t.getVersionCaseId()), gradersByTrial.get(t.getId()));
        }
    }

    private static void appendFailedTrialRow(
            StringBuilder md,
            EvalTrialEntity t,
            EvalVersionCaseEntity vc,
            List<EvalGraderResultEntity> graderResults) {
        String caseKey = vc != null ? vc.getCaseKey() : t.getDraftCaseId();
        String reason = resolveFailureReason(t, graderResults);
        String humanCol = formatHumanOverride(t);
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
