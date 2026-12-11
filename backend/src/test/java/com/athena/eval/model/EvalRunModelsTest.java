package com.athena.eval.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.config.JacksonConfig;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.worker.EvalExecutionOverrides;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class EvalRunModelsTest {

    private static final ObjectMapper JSONB = JacksonConfig.createJsonbMapper();

    @Test
    void roundTripsSnakeCaseJsonbAndPreservesNullableOverrideLists() throws Exception {
        ExecutionOverrides overrides =
                new ExecutionOverrides(
                        "mprof_1",
                        0.3,
                        0.9,
                        2048,
                        "medium",
                        "override sys",
                        "override proj",
                        List.of(),
                        null,
                        List.of("sub_1"),
                        5,
                        true,
                        0.4,
                        "READ_ONLY_LIVE");
        String overridesJson = JSONB.writeValueAsString(overrides);
        assertThat(overridesJson)
                .contains("model_profile_id", "reasoning_effort", "skill_ids", "score_threshold",
                        "tool_execution_mode")
                .doesNotContain("mcp_server_ids");
        ExecutionOverrides reparsedOverrides =
                JSONB.readValue(overridesJson, ExecutionOverrides.class);
        assertThat(reparsedOverrides).isEqualTo(overrides);
        assertThat(reparsedOverrides.skillIds()).isEmpty();
        assertThat(reparsedOverrides.mcpServerIds()).isNull();

        BudgetConfig budget =
                new BudgetConfig(
                        50_000L,
                        new BigDecimal("1.50"),
                        90,
                        new BigDecimal("2.5"),
                        new BigDecimal("10.0"),
                        6,
                        12);
        String budgetJson = JSONB.writeValueAsString(budget);
        assertThat(budgetJson)
                .contains("max_tokens", "max_cost_usd", "input_cost_per_million_tokens");
        assertThat(JSONB.readValue(budgetJson, BudgetConfig.class)).isEqualTo(budget);

        JudgeConfig judge = new JudgeConfig("mprof_judge");
        assertThat(JSONB.readValue(JSONB.writeValueAsString(judge), JudgeConfig.class))
                .isEqualTo(judge);

        RunSummaryMetrics summary = RunSummaryMetrics.initial(10);
        String summaryJson = JSONB.writeValueAsString(summary);
        assertThat(summaryJson)
                .contains("total_trials", "completed_trials")
                .doesNotContain("mean_score");
        assertThat(JSONB.readValue(summaryJson, RunSummaryMetrics.class)).isEqualTo(summary);
    }

    @Test
    void validatesExecutionOverridesBoundsAndEnums() {
        assertThatThrownBy(
                        () ->
                                EvalExecutionOverrides.validate(
                                        new ExecutionOverrides(
                                                null, 2.5, null, null, null, null, null, null, null,
                                                null, null, null, null)))
                .isInstanceOf(DomainException.class);

        assertThatThrownBy(
                        () ->
                                EvalExecutionOverrides.validate(
                                        new ExecutionOverrides(
                                                null, null, null, null, "ultra", null, null, null,
                                                null, null, null, null, null)))
                .isInstanceOf(DomainException.class);

        assertThatThrownBy(
                        () ->
                                EvalExecutionOverrides.validate(
                                        new ExecutionOverrides(
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                List.of(" "),
                                                null,
                                                null,
                                                null,
                                                null,
                                                null)))
                .isInstanceOf(DomainException.class);

        assertThatThrownBy(
                        () ->
                                EvalExecutionOverrides.validate(
                                        new ExecutionOverrides(
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                "INVALID_MODE")))
                .isInstanceOf(DomainException.class);

        EvalExecutionOverrides.validate(
                new ExecutionOverrides(
                        null, null, null, null, null, null, null, null, null, null, null, null,
                        null, "MOCK_EXTERNAL"));
    }
}
