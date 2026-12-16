package com.athena.eval.service;

import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.mapper.EvalDatasetMapper;
import com.athena.eval.mapper.EvalDatasetVersionMapper;
import com.athena.eval.mapper.EvalGraderResultMapper;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalModels.EvalCostDailyPoint;
import com.athena.eval.model.EvalModels.EvalCostDatasetBreakdown;
import com.athena.eval.model.EvalModels.EvalCostReportResponse;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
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

        private static final DateTimeFormatter UTC_DATE = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC);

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
                String normalizedDatasetId = datasetId != null && !datasetId.isBlank() ? datasetId.trim() : null;
                List<EvalRunEntity> runs = queryRunsInWindow(normalizedDatasetId, days);
                Map<String, String> datasetNames = loadDatasetNames(runs);

                CostAggregation agg = aggregateCost(runs, datasetNames);
                List<EvalCostDailyPoint> daily = buildDailyPoints(agg.dailyMap);
                List<EvalCostDatasetBreakdown> byDataset = buildDatasetBreakdown(agg.datasetMap);

                int runCount = runs.size();
                long totalTokens = agg.total.inputTokens + agg.total.outputTokens;
                BigDecimal scaledTotalCost = agg.total.totalCost.setScale(6, RoundingMode.HALF_UP);
                BigDecimal avgCostPerRun = runCount > 0
                                ? scaledTotalCost.divide(
                                                BigDecimal.valueOf(runCount), 6, RoundingMode.HALF_UP)
                                : BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP);
                double avgTokensPerTrial = agg.total.trialCount > 0
                                ? round2((double) totalTokens / agg.total.trialCount)
                                : 0.0;

                return new EvalCostReportResponse(
                                days,
                                normalizedDatasetId,
                                runCount,
                                agg.total.trialCount,
                                agg.total.inputTokens,
                                agg.total.outputTokens,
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
                return EvalReportExportSupport.renderJUnitXml(
                                run,
                                trials,
                                evalRunService.loadVersionCaseMap(trials),
                                loadGradersByTrial(trials),
                                clock.instant());
        }

        public String generateMarkdownSummary(
                        AuthContext actor, String runId, Double gatePassRate) {
                EvalAuthHelper.requireSuperAdmin(actor);
                EvalRunEntity run = evalRunService.requireRun(runId);
                EvalDatasetEntity dataset = run.getDatasetId() != null ? datasetMapper.selectById(run.getDatasetId())
                                : null;
                EvalDatasetVersionEntity version = run.getDatasetVersionId() != null
                                ? versionMapper.selectById(run.getDatasetVersionId())
                                : null;
                List<EvalTrialEntity> trials = loadTrials(run.getId());
                return EvalReportExportSupport.renderMarkdownSummary(
                                run,
                                dataset,
                                version,
                                trials,
                                evalRunService.loadVersionCaseMap(trials),
                                loadGradersByTrial(trials),
                                gatePassRate);
        }

        @SuppressWarnings("null")
        private List<EvalRunEntity> queryRunsInWindow(String normalizedDatasetId, int days) {
                Instant since = clock.instant().minus(days, ChronoUnit.DAYS);
                LambdaQueryWrapper<EvalRunEntity> wrapper = new LambdaQueryWrapper<EvalRunEntity>()
                                .ge(EvalRunEntity::getCreatedAt, since);
                if (normalizedDatasetId != null) {
                        wrapper.eq(EvalRunEntity::getDatasetId, normalizedDatasetId);
                }
                wrapper.orderByAsc(EvalRunEntity::getCreatedAt);
                return evalRunMapper.selectList(wrapper);
        }

        @SuppressWarnings("null")
        private Map<String, String> loadDatasetNames(List<EvalRunEntity> runs) {
                Set<String> datasetIds = runs.stream()
                                .map(EvalRunEntity::getDatasetId)
                                .filter(Objects::nonNull)
                                .collect(Collectors.toSet());
                Map<String, String> datasetNames = new LinkedHashMap<>();
                if (datasetIds.isEmpty()) {
                        return datasetNames;
                }
                List<EvalDatasetEntity> datasets = datasetMapper.selectByIds(datasetIds);
                if (datasets != null) {
                        for (EvalDatasetEntity ds : datasets) {
                                datasetNames.put(ds.getId(), ds.getName());
                        }
                }
                return datasetNames;
        }

        private CostAggregation aggregateCost(
                        List<EvalRunEntity> runs, Map<String, String> datasetNames) {
                CostAggregation agg = new CostAggregation();
                for (EvalRunEntity run : runs) {
                        accumulateRun(agg, run, datasetNames);
                }
                return agg;
        }

        private void accumulateRun(
                        CostAggregation agg, EvalRunEntity run, Map<String, String> datasetNames) {
                RunSummaryMetrics m = run.getSummaryMetrics() != null ? run.getSummaryMetrics()
                                : RunSummaryMetrics.EMPTY;
                int runTrials = m.totalTrials() != null ? m.totalTrials() : 0;
                int completedTrials = m.completedTrials() != null ? m.completedTrials() : 0;
                int passedTrials = m.passedTrials() != null ? m.passedTrials() : 0;
                long inTok = m.totalInputTokens() != null ? m.totalInputTokens() : 0L;
                long outTok = m.totalOutputTokens() != null ? m.totalOutputTokens() : 0L;
                BigDecimal runCost = m.totalCostUsd() != null ? m.totalCostUsd() : BigDecimal.ZERO;

                agg.total.record(runTrials, completedTrials, passedTrials, inTok, outTok, runCost);

                String dateKey = UTC_DATE.format(run.getCreatedAt() != null ? run.getCreatedAt() : clock.instant());
                agg.dailyMap.computeIfAbsent(dateKey, k -> new CostBucket(dateKey, dateKey))
                                .record(runTrials, completedTrials, passedTrials, inTok, outTok, runCost);

                String dsId = run.getDatasetId() != null ? run.getDatasetId() : "unknown";
                agg.datasetMap.computeIfAbsent(
                                dsId, k -> new CostBucket(dsId, datasetNames.getOrDefault(dsId, dsId)))
                                .record(runTrials, completedTrials, passedTrials, inTok, outTok, runCost);
        }

        private static List<EvalCostDailyPoint> buildDailyPoints(Map<String, CostBucket> dailyMap) {
                List<EvalCostDailyPoint> daily = new ArrayList<>(dailyMap.size());
                for (Map.Entry<String, CostBucket> entry : dailyMap.entrySet()) {
                        CostBucket acc = entry.getValue();
                        double passRate = acc.completedTrials > 0
                                        ? EvalRunSummarySupport.round4((double) acc.passedTrials / acc.completedTrials)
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
                return daily;
        }

        private static List<EvalCostDatasetBreakdown> buildDatasetBreakdown(Map<String, CostBucket> datasetMap) {
                return datasetMap.values().stream()
                                .sorted(
                                                Comparator.comparing((CostBucket a) -> a.totalCost)
                                                                .reversed()
                                                                .thenComparing(
                                                                                (CostBucket a) -> a.inputTokens
                                                                                                + a.outputTokens,
                                                                                Comparator.reverseOrder()))
                                .map(
                                                a -> new EvalCostDatasetBreakdown(
                                                                a.key,
                                                                a.label,
                                                                a.runCount,
                                                                a.trialCount,
                                                                a.inputTokens,
                                                                a.outputTokens,
                                                                a.totalCost.setScale(6, RoundingMode.HALF_UP)))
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
                Set<String> trialIds = trials.stream()
                                .map(EvalTrialEntity::getId)
                                .filter(Objects::nonNull)
                                .collect(Collectors.toSet());
                if (trialIds.isEmpty()) {
                        return Map.of();
                }
                List<EvalGraderResultEntity> rows = graderResultMapper.selectList(
                                new LambdaQueryWrapper<EvalGraderResultEntity>()
                                                .in(EvalGraderResultEntity::getTrialId, trialIds)
                                                .orderByAsc(EvalGraderResultEntity::getCreatedAt));
                return rows.stream().collect(Collectors.groupingBy(EvalGraderResultEntity::getTrialId));
        }

        private static double round2(double value) {
                return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).doubleValue();
        }

        private static final class CostAggregation {
                final CostBucket total = new CostBucket("total", "total");
                final Map<String, CostBucket> dailyMap = new TreeMap<>();
                final Map<String, CostBucket> datasetMap = new LinkedHashMap<>();
        }

        private static final class CostBucket {
                final String key;
                final String label;
                int runCount;
                int trialCount;
                int completedTrials;
                int passedTrials;
                long inputTokens;
                long outputTokens;
                BigDecimal totalCost = BigDecimal.ZERO;

                CostBucket(String key, String label) {
                        this.key = key;
                        this.label = label;
                }

                void record(
                                int trials,
                                int completed,
                                int passed,
                                long inTok,
                                long outTok,
                                BigDecimal cost) {
                        this.runCount++;
                        this.trialCount += trials;
                        this.completedTrials += completed;
                        this.passedTrials += passed;
                        this.inputTokens += inTok;
                        this.outputTokens += outTok;
                        this.totalCost = this.totalCost.add(cost);
                }
        }
}
