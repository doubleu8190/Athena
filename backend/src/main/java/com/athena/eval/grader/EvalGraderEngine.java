package com.athena.eval.grader;

import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.mapper.EvalGraderResultMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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

    @SuppressWarnings("unchecked")
    public GradingOutcome evaluateAndPersist(TrialEvidence evidence) {
        Instant now = clock.instant();
        Object rawGraders =
                evidence.casePayload() != null ? evidence.casePayload().get("graders") : null;
        List<Map<String, Object>> graderDefs = new ArrayList<>();
        if (rawGraders instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    graderDefs.add((Map<String, Object>) m);
                }
            }
        }

        if (graderDefs.isEmpty()) {
            // 若用例未配置评分器，默认仅检查回复非空
            boolean nonEmpty =
                    evidence.finalAssistantReply() != null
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
            Map<String, Object> def = graderDefs.get(i);
            String type = def.get("type") != null ? def.get("type").toString() : "rule";
            String name =
                    def.get("name") != null
                            ? def.get("name").toString()
                            : type + "_" + (i + 1);
            double weight = def.get("weight") instanceof Number n ? n.doubleValue() : 1.0;

            EvalGraderResultEntity item =
                    "llm_judge".equalsIgnoreCase(type)
                            ? llmJudgeGrader.evaluate(
                                    evidence.trialId(), name, def, evidence, now)
                            : ruleGraderEvaluator.evaluate(
                                    evidence.trialId(), name, def, evidence, now);

            graderResultMapper.insert(item);
            results.add(item);

            weightedScoreSum += item.getScore().doubleValue() * weight;
            weightSum += weight;
            if (!Boolean.TRUE.equals(item.getPassed())) {
                allPassed = false;
            }
            if (item.getEvidenceJson() != null
                    && Boolean.TRUE.equals(item.getEvidenceJson().get("grader_error"))) {
                hasGraderError = true;
                if (firstGraderError == null) {
                    firstGraderError =
                            item.getReasoning() != null
                                    ? item.getReasoning()
                                    : "grader_error:" + name;
                }
            }
        }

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
