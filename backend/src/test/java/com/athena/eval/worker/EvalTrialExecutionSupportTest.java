package com.athena.eval.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.TestProperties;
import com.athena.config.properties.EvalProperties;
import com.athena.eval.model.EvalRunModels.BudgetConfig;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

class EvalTrialExecutionSupportTest {

    @Test
    void estimateTrialCostPrefersBudgetRatesAndFallsBackToConfiguredDefaults() {
        EvalProperties properties =
                TestProperties.eval()
                        .inputCostPer1mTokensUsd(new BigDecimal("0.5"))
                        .outputCostPer1mTokensUsd(new BigDecimal("1.5"))
                        .build();

        BigDecimal withBudget =
                EvalTrialExecutionSupport.estimateTrialCost(
                        1_000_000,
                        1_000_000,
                        new BudgetConfig(
                                null,
                                null,
                                null,
                                new BigDecimal("2.00"),
                                new BigDecimal("4.00"),
                                null,
                                null,
                                null),
                        properties);
        assertThat(withBudget).isEqualByComparingTo("6.000000");

        BigDecimal fallback =
                EvalTrialExecutionSupport.estimateTrialCost(
                        1_000_000, 1_000_000, BudgetConfig.EMPTY, properties);
        assertThat(fallback).isEqualByComparingTo("2.000000");

        BigDecimal partialOverride =
                EvalTrialExecutionSupport.estimateTrialCost(
                        1_000,
                        2_000,
                        new BudgetConfig(
                                null,
                                null,
                                null,
                                new BigDecimal("3.0"),
                                null,
                                null,
                                null,
                                null),
                        properties);
        assertThat(partialOverride).isEqualByComparingTo("0.006000");
    }
}
