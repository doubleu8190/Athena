package com.athena.eval.worker;

import com.athena.config.properties.EvalProperties;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.model.EvalCaseModels.AttachmentRef;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalRunModels.BudgetConfig;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/** 评测 Trial 执行期的无状态计算与参数提取辅助方法。 */
final class EvalTrialExecutionSupport {

    private static final BigDecimal TOKENS_PER_MILLION = BigDecimal.valueOf(1_000_000L);

    private EvalTrialExecutionSupport() {}

    static int resolveTrialTimeoutSeconds(BudgetConfig budget, EvalProperties evalProperties) {
        if (budget != null
                && budget.trialTimeoutSeconds() != null
                && budget.trialTimeoutSeconds() > 0) {
            return budget.trialTimeoutSeconds();
        }
        return evalProperties.defaultTrialTimeoutSeconds();
    }

    static int resolveGradingTimeoutSeconds(EvalRunEntity evalRun, EvalProperties evalProperties) {
        BudgetConfig budget = evalRun != null ? evalRun.getBudgetConfig() : null;
        if (budget != null
                && budget.gradingTimeoutSeconds() != null
                && budget.gradingTimeoutSeconds() > 0) {
            return budget.gradingTimeoutSeconds();
        }
        return evalProperties.defaultGradingTimeoutSeconds();
    }

    static BigDecimal estimateTrialCost(
            int inputTokens, int outputTokens, BudgetConfig budget, EvalProperties evalProperties) {
        BigDecimal inputRate =
                budget != null && budget.inputCostPerMillionTokens() != null
                        ? budget.inputCostPerMillionTokens()
                        : evalProperties.inputCostPer1mTokensUsd();
        BigDecimal outputRate =
                budget != null && budget.outputCostPerMillionTokens() != null
                        ? budget.outputCostPerMillionTokens()
                        : evalProperties.outputCostPer1mTokensUsd();
        return BigDecimal.valueOf(inputTokens)
                .multiply(inputRate)
                .add(BigDecimal.valueOf(outputTokens).multiply(outputRate))
                .divide(TOKENS_PER_MILLION, 6, RoundingMode.HALF_UP);
    }

    static boolean exceedsMaxTurns(BudgetConfig budget, int turnCount) {
        return budget != null && budget.maxTurns() != null && turnCount > budget.maxTurns();
    }

    static List<String> extractAttachmentIds(ContextSetup setup) {
        if (setup == null || setup.attachments() == null) {
            return List.of();
        }
        List<String> ids = new ArrayList<>();
        for (AttachmentRef ref : setup.attachments()) {
            if (ref != null && ref.fileId() != null && !ref.fileId().isBlank()) {
                ids.add(ref.fileId().trim());
            }
        }
        return ids;
    }

    static List<String> extractUserTurns(List<EvalTurn> turns, boolean followUpOnly) {
        if (turns == null || turns.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (EvalTurn turn : turns) {
            if (turn == null || turn.content() == null || turn.content().isBlank()) {
                continue;
            }
            if (followUpOnly == turn.isInputAnswer()) {
                out.add(turn.content().trim());
            }
        }
        return out;
    }
}
