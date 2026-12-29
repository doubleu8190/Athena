package com.athena.config.properties;

import com.athena.common.enums.EvalToolExecutionMode;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.math.BigDecimal;

@ConfigurationProperties(prefix = "athena.eval")
public record EvalProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("4") int maxConcurrency,
        @DefaultValue("4") int gradingMaxConcurrency,
        @DefaultValue("1500") long pollIntervalMs,
        @DefaultValue("30000") long reclaimIntervalMs,
        @DefaultValue("120") int defaultTrialTimeoutSeconds,
        @DefaultValue("120") int defaultGradingTimeoutSeconds,
        @DefaultValue("0") BigDecimal inputCostPer1mTokensUsd,
        @DefaultValue("0") BigDecimal outputCostPer1mTokensUsd,
        @DefaultValue("mock_external") EvalToolExecutionMode defaultToolExecutionMode,
        @DefaultValue("60") int trialLeaseSeconds,
        @DefaultValue("10000") long leaseRenewIntervalMs) {

    public EvalProperties {
        if (inputCostPer1mTokensUsd == null) {
            inputCostPer1mTokensUsd = BigDecimal.ZERO;
        }
        if (outputCostPer1mTokensUsd == null) {
            outputCostPer1mTokensUsd = BigDecimal.ZERO;
        }
        if (defaultToolExecutionMode == null) {
            defaultToolExecutionMode = EvalToolExecutionMode.MOCK_EXTERNAL;
        }
    }

    public static EvalProperties defaults() {
        return new EvalProperties(
                true,
                4,
                4,
                1500L,
                30000L,
                120,
                120,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                EvalToolExecutionMode.MOCK_EXTERNAL,
                60,
                10000L);
    }
}
