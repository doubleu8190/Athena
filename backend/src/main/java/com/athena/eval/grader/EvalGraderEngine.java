package com.athena.eval.grader;

import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.mapper.EvalGraderResultMapper;
import com.athena.eval.model.EvalCaseModels.GraderSpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** 评测评分器编排引擎：执行规则断言与 LLM-as-a-Judge，落库明细并汇总自动评分。 */
@Component
public class EvalGraderEngine {

    public record GradingOutcome(
            BigDecimal autoScore,
            boolean autoPassed,
            List<EvalGraderResultEntity> results,
            boolean hasGraderError,
            String graderErrorMessage,
            boolean timedOut) {
        public GradingOutcome(
                BigDecimal autoScore, boolean autoPassed, List<EvalGraderResultEntity> results) {
            this(autoScore, autoPassed, results, false, null, false);
        }

        public GradingOutcome(
                BigDecimal autoScore,
                boolean autoPassed,
                List<EvalGraderResultEntity> results,
                boolean hasGraderError,
                String graderErrorMessage) {
            this(autoScore, autoPassed, results, hasGraderError, graderErrorMessage, false);
        }
    }

    private final RuleGraderEvaluator ruleGraderEvaluator;
    private final LlmJudgeGrader llmJudgeGrader;
    private final EvalGraderResultMapper graderResultMapper;
    private final Clock clock;

    @Autowired
    public EvalGraderEngine(
            RuleGraderEvaluator ruleGraderEvaluator,
            LlmJudgeGrader llmJudgeGrader,
            EvalGraderResultMapper graderResultMapper,
            Clock clock) {
        this.ruleGraderEvaluator = ruleGraderEvaluator;
        this.llmJudgeGrader = llmJudgeGrader;
        this.graderResultMapper = graderResultMapper;
        this.clock = clock;
    }

    public GradingOutcome evaluateAndPersist(TrialEvidence evidence) {
        Instant now = clock.instant();
        List<GraderSpec> graderDefs =
                evidence.casePayload() != null ? evidence.casePayload().graders() : List.of();

        if (isGradingTimedOut(evidence, now)) {
            return gradingTimeoutOutcome(List.of());
        }
        if (graderDefs.isEmpty()) {
            // 若用例未配置评分器，默认仅检查回复非空
            return gradeWithoutGraders(evidence);
        }

        List<EvalGraderResultEntity> results = new ArrayList<>(graderDefs.size());
        ScoreAccumulator accumulator = new ScoreAccumulator();
        for (int i = 0; i < graderDefs.size(); i++) {
            if (isGradingTimedOut(evidence, clock.instant())) {
                return gradingTimeoutOutcome(List.of());
            }
            GraderSpec def = graderDefs.get(i);
            EvalGraderResultEntity item;
            try {
                item = evaluateGrader(evidence, def, i, now);
            } catch (EvalGradingTimeoutException ex) {
                return gradingTimeoutOutcome(List.of());
            }
            results.add(item);
            accumulator.record(item, def.effectiveWeight());
        }
        // 全部评分器完成且未超时后统一落库，避免超时终态残留部分评分明细
        for (EvalGraderResultEntity item : results) {
            graderResultMapper.insert(item);
        }
        return accumulator.toOutcome(results);
    }

    private EvalGraderResultEntity evaluateGrader(
            TrialEvidence evidence, GraderSpec def, int index, Instant now) {
        String name = def.effectiveName(index);
        return def.isLlmJudge()
                ? llmJudgeGrader.evaluate(evidence.trialId(), name, def, evidence, clock.instant())
                : ruleGraderEvaluator.evaluate(evidence.trialId(), name, def, evidence, now);
    }

    private static GradingOutcome gradeWithoutGraders(TrialEvidence evidence) {
        boolean nonEmpty =
                evidence.finalAssistantReply() != null && !evidence.finalAssistantReply().isBlank();
        return new GradingOutcome(nonEmpty ? BigDecimal.ONE : BigDecimal.ZERO, nonEmpty, List.of());
    }

    private static boolean isGradingTimedOut(TrialEvidence evidence, Instant now) {
        return evidence.deadline() != null && now.isAfter(evidence.deadline());
    }

    private static GradingOutcome gradingTimeoutOutcome(List<EvalGraderResultEntity> results) {
        return new GradingOutcome(
                BigDecimal.ZERO, false, List.copyOf(results), true, "eval_grading_timeout", true);
    }

    private static final class ScoreAccumulator {

        private double weightedScoreSum;
        private double weightSum;
        private boolean allPassed = true;
        private boolean hasGraderError;
        private String firstGraderError;

        void record(EvalGraderResultEntity item, double weight) {
            weightedScoreSum += item.getScore().doubleValue() * weight;
            weightSum += weight;
            if (!Boolean.TRUE.equals(item.getPassed())) {
                allPassed = false;
            }
            if (item.getEvidence() != null && item.getEvidence().hasGraderError()) {
                hasGraderError = true;
                if (firstGraderError == null) {
                    firstGraderError =
                            item.getReasoning() != null
                                    ? item.getReasoning()
                                    : "grader_error:" + item.getGraderName();
                }
            }
        }

        GradingOutcome toOutcome(List<EvalGraderResultEntity> results) {
            BigDecimal autoScore =
                    weightSum > 0.0
                            ? BigDecimal.valueOf(weightedScoreSum / weightSum)
                                    .setScale(4, RoundingMode.HALF_UP)
                            : BigDecimal.ZERO;
            return new GradingOutcome(
                    autoScore,
                    allPassed && !hasGraderError,
                    results,
                    hasGraderError,
                    firstGraderError);
        }
    }
}
