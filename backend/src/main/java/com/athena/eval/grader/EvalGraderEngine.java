package com.athena.eval.grader;

import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.mapper.EvalGraderResultMapper;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 评测评分器编排引擎：执行规则断言与 LLM-as-a-Judge，落库明细并汇总自动评分。
 */
@Component
public class EvalGraderEngine {

    public record GradingOutcome(
            BigDecimal autoScore,
            boolean autoPassed,
            List<EvalGraderResultEntity> results,
            boolean hasGraderError,
            String graderErrorMessage) {
        public GradingOutcome(
                BigDecimal autoScore, boolean autoPassed, List<EvalGraderResultEntity> results) {
            this(autoScore, autoPassed, results, false, null);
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
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public GradingOutcome evaluateAndPersist(TrialEvidence evidence) {
        Instant now = clock.instant();
        List<GraderSpec> graderDefs =
                evidence.casePayload() != null ? evidence.casePayload().graders() : List.of();

        if (graderDefs.isEmpty()) {
            // 若用例未配置评分器，默认仅检查回复非空
            boolean nonEmpty = evidence.finalAssistantReply() != null
                    && !evidence.finalAssistantReply().isBlank();
            return new GradingOutcome(
                    nonEmpty ? BigDecimal.ONE : BigDecimal.ZERO, nonEmpty, List.of());
        }

        List<EvalGraderResultEntity> results = new ArrayList<>(graderDefs.size());
        double weightedScoreSum = 0.0;
        double weightSum = 0.0;
        boolean allPassed = true;
        boolean hasGraderError = false;
        String firstGraderError = null;

        for (int i = 0; i < graderDefs.size(); i++) {
            GraderSpec def = graderDefs.get(i);
            String name = def.effectiveName(i);
            double weight = def.effectiveWeight();

            EvalGraderResultEntity item = def.isLlmJudge()
                    ? llmJudgeGrader.evaluate(
                            evidence.trialId(), name, def, evidence, clock.instant())
                    : ruleGraderEvaluator.evaluate(
                            evidence.trialId(), name, def, evidence, now);

            graderResultMapper.insert(item);
            results.add(item);

            weightedScoreSum += item.getScore().doubleValue() * weight;
            weightSum += weight;
            if (!Boolean.TRUE.equals(item.getPassed())) {
                allPassed = false;
            }
            if (item.getEvidence() != null && item.getEvidence().hasGraderError()) {
                hasGraderError = true;
                if (firstGraderError == null) {
                    firstGraderError = item.getReasoning() != null
                            ? item.getReasoning()
                            : "grader_error:" + name;
                }
            }
        }

        BigDecimal autoScore = weightSum > 0.0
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
