package com.athena.config.properties;

import java.time.Duration;

public class LlmProperties {

    private long defaultTriggerTokens = 48_000L;
    private double defaultTriggerRatio = 0.75;
    private double defaultRecentRatio = 0.25;
    private long defaultRecentTokenCap = 20_000L;
    private double defaultSummaryRatio = 0.08;
    private long defaultSummaryTokenCap = 4_000L;
    private long cancelPollIntervalMillis = 1_000L;

    public long getDefaultTriggerTokens() {
        return defaultTriggerTokens;
    }

    public void setDefaultTriggerTokens(long defaultTriggerTokens) {
        if (defaultTriggerTokens > 0L) {
            this.defaultTriggerTokens = defaultTriggerTokens;
        }
    }

    public double getDefaultTriggerRatio() {
        return defaultTriggerRatio;
    }

    public void setDefaultTriggerRatio(double defaultTriggerRatio) {
        if (Double.isFinite(defaultTriggerRatio)
                && defaultTriggerRatio > 0.0
                && defaultTriggerRatio < 1.0) {
            this.defaultTriggerRatio = defaultTriggerRatio;
        }
    }

    public double getDefaultRecentRatio() {
        return defaultRecentRatio;
    }

    public void setDefaultRecentRatio(double defaultRecentRatio) {
        if (Double.isFinite(defaultRecentRatio)
                && defaultRecentRatio > 0.0
                && defaultRecentRatio < 1.0) {
            this.defaultRecentRatio = defaultRecentRatio;
        }
    }

    public long getDefaultRecentTokenCap() {
        return defaultRecentTokenCap;
    }

    public void setDefaultRecentTokenCap(long defaultRecentTokenCap) {
        if (defaultRecentTokenCap > 0L) {
            this.defaultRecentTokenCap = defaultRecentTokenCap;
        }
    }

    public double getDefaultSummaryRatio() {
        return defaultSummaryRatio;
    }

    public void setDefaultSummaryRatio(double defaultSummaryRatio) {
        if (Double.isFinite(defaultSummaryRatio)
                && defaultSummaryRatio > 0.0
                && defaultSummaryRatio < 1.0) {
            this.defaultSummaryRatio = defaultSummaryRatio;
        }
    }

    public long getDefaultSummaryTokenCap() {
        return defaultSummaryTokenCap;
    }

    public void setDefaultSummaryTokenCap(long defaultSummaryTokenCap) {
        if (defaultSummaryTokenCap > 0L) {
            this.defaultSummaryTokenCap = defaultSummaryTokenCap;
        }
    }

    public long getCancelPollIntervalMillis() {
        return cancelPollIntervalMillis;
    }

    public void setCancelPollIntervalMillis(long cancelPollIntervalMillis) {
        if (cancelPollIntervalMillis >= 20L) {
            this.cancelPollIntervalMillis = cancelPollIntervalMillis;
        }
    }

    public Duration resolveCancelPollInterval() {
        return Duration.ofMillis(Math.max(20L, cancelPollIntervalMillis));
    }
}
