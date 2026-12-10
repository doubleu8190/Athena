package com.athena.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 评测 Trial 强类型轨迹汇总模型（映射 eval_trials.trajectory_summary_json）。
 */
public final class EvalTrialModels {

    private EvalTrialModels() {}

    /**
     * 单次 Trial 执行轨迹摘要（映射 trajectory_summary_json）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TrajectorySummary(
            List<String> toolNames,
            Integer toolCallCount,
            Long mockCallCount,
            Integer turnsExecuted,
            List<InterruptDecision> interruptDecisions) {

        public static final TrajectorySummary EMPTY =
                new TrajectorySummary(null, null, null, null, null);

        public TrajectorySummary {
            toolNames = copyNullableList(toolNames);
            interruptDecisions = copyNullableList(interruptDecisions);
        }
    }

    /**
     * Trial 执行过程中的自动中断决策记录（用户输入回答或工具审批决定）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record InterruptDecision(
            String runId,
            String toolCallId,
            String inputRequestId,
            String action,
            String comment) {

        public static InterruptDecision inputAnswer(String runId, String inputRequestId) {
            return new InterruptDecision(runId, null, inputRequestId, "answer", null);
        }

        public static InterruptDecision approvalFailed(String runId, String toolCallId) {
            return new InterruptDecision(runId, toolCallId, null, "fail", null);
        }

        public static InterruptDecision toolApproval(
                String runId, String toolCallId, String action, String comment) {
            return new InterruptDecision(runId, toolCallId, null, action, comment);
        }
    }

    private static <T> List<T> copyNullableList(List<T> source) {
        if (source == null) {
            return null;
        }
        return Collections.unmodifiableList(new ArrayList<>(source));
    }
}
