package com.athena.eval.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.config.JacksonConfig;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.eval.model.EvalRunModels.TargetConfig;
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
        TargetConfig target =
                new TargetConfig(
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
                        0.4);
        String targetJson = JSONB.writeValueAsString(target);
        assertThat(targetJson)
                .contains("model_profile_id", "reasoning_effort", "skill_ids", "score_threshold")
                .doesNotContain("mcp_server_ids");
        TargetConfig reparsedTarget = JSONB.readValue(targetJson, TargetConfig.class);
        assertThat(reparsedTarget).isEqualTo(target);
        assertThat(reparsedTarget.skillIds()).isEmpty();
        assertThat(reparsedTarget.mcpServerIds()).isNull();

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
    void validatesTargetConfigBoundsAndEnums() {
        assertThatThrownBy(
                        () ->
                                EvalExecutionOverrides.validate(
                                        new TargetConfig(
                                                null, 2.5, null, null, null, null, null, null, null,
                                                null, null, null, null)))
                .isInstanceOf(DomainException.class);

        assertThatThrownBy(
                        () ->
                                EvalExecutionOverrides.validate(
                                        new TargetConfig(
                                                null, null, null, null, "ultra", null, null, null,
                                                null, null, null, null, null)))
                .isInstanceOf(DomainException.class);

        assertThatThrownBy(
                        () ->
                                EvalExecutionOverrides.validate(
                                        new TargetConfig(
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
    }
}
