package com.athena.config.properties;

import com.athena.common.enums.EvalToolExecutionMode;
import java.math.BigDecimal;

public class EvalProperties {
    private boolean enabled = true;
    private int maxConcurrency = 4;
    private int gradingMaxConcurrency = 4;
    private long pollIntervalMs = 1500;
    private int defaultTrialTimeoutSeconds = 120;
    private int defaultGradingTimeoutSeconds = 120;
    private BigDecimal inputCostPer1mTokensUsd = BigDecimal.ZERO;
    private BigDecimal outputCostPer1mTokensUsd = BigDecimal.ZERO;
    private EvalToolExecutionMode defaultToolExecutionMode = EvalToolExecutionMode.MOCK_EXTERNAL;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getMaxConcurrency() {
        return maxConcurrency;
    }

    public void setMaxConcurrency(int maxConcurrency) {
        this.maxConcurrency = maxConcurrency;
    }

    public int getGradingMaxConcurrency() {
        return gradingMaxConcurrency;
    }

    public void setGradingMaxConcurrency(int gradingMaxConcurrency) {
        this.gradingMaxConcurrency = gradingMaxConcurrency;
    }

    public long getPollIntervalMs() {
        return pollIntervalMs;
    }

    public void setPollIntervalMs(long pollIntervalMs) {
        this.pollIntervalMs = pollIntervalMs;
    }

    public int getDefaultTrialTimeoutSeconds() {
        return defaultTrialTimeoutSeconds;
    }

    public void setDefaultTrialTimeoutSeconds(int defaultTrialTimeoutSeconds) {
        this.defaultTrialTimeoutSeconds = defaultTrialTimeoutSeconds;
    }

    public int getDefaultGradingTimeoutSeconds() {
        return defaultGradingTimeoutSeconds;
    }

    public void setDefaultGradingTimeoutSeconds(int defaultGradingTimeoutSeconds) {
        this.defaultGradingTimeoutSeconds = defaultGradingTimeoutSeconds;
    }

    public BigDecimal getInputCostPer1mTokensUsd() {
        return inputCostPer1mTokensUsd;
    }

    public void setInputCostPer1mTokensUsd(BigDecimal inputCostPer1mTokensUsd) {
        this.inputCostPer1mTokensUsd = inputCostPer1mTokensUsd;
    }

    public BigDecimal getOutputCostPer1mTokensUsd() {
        return outputCostPer1mTokensUsd;
    }

    public void setOutputCostPer1mTokensUsd(BigDecimal outputCostPer1mTokensUsd) {
        this.outputCostPer1mTokensUsd = outputCostPer1mTokensUsd;
    }

    public EvalToolExecutionMode getDefaultToolExecutionMode() {
        return defaultToolExecutionMode;
    }

    public void setDefaultToolExecutionMode(EvalToolExecutionMode defaultToolExecutionMode) {
        this.defaultToolExecutionMode =
                defaultToolExecutionMode != null
                        ? defaultToolExecutionMode
                        : EvalToolExecutionMode.MOCK_EXTERNAL;
    }
}
