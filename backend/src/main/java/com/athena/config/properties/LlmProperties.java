package com.athena.config.properties;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.llm")
public record LlmProperties(
        @DefaultValue("48000") long defaultTriggerTokens,
        @DefaultValue("0.75") double defaultTriggerRatio,
        @DefaultValue("0.55") double defaultTargetRatio,
        @DefaultValue("0.25") double defaultRecentRatio,
        @DefaultValue("20000") long defaultRecentTokenCap,
        @DefaultValue("0.08") double defaultSummaryRatio,
        @DefaultValue("4000") long defaultSummaryTokenCap,
        @DefaultValue("1000") long cancelPollIntervalMillis,
        @DefaultValue("16000") int compressionChunkMaxInputTokens,
        @DefaultValue("4") int episodeFoldBatchSize,
        @DefaultValue("4000") int maxToolResultContextChars,
        @DefaultValue("true") boolean piiMaskingEnabled) {

    public LlmProperties {
        if (defaultTriggerTokens <= 0L) {
            defaultTriggerTokens = 48_000L;
        }
        defaultTriggerRatio = normalizeRatio(defaultTriggerRatio, 0.75);
        defaultTargetRatio = normalizeRatio(defaultTargetRatio, 0.55);
        defaultRecentRatio = normalizeRatio(defaultRecentRatio, 0.25);
        if (defaultRecentTokenCap <= 0L) {
            defaultRecentTokenCap = 20_000L;
        }
        defaultSummaryRatio = normalizeRatio(defaultSummaryRatio, 0.08);
        if (defaultSummaryTokenCap <= 0L) {
            defaultSummaryTokenCap = 4_000L;
        }
        if (cancelPollIntervalMillis < 20L) {
            cancelPollIntervalMillis = 1_000L;
        }
        if (compressionChunkMaxInputTokens <= 0) {
            compressionChunkMaxInputTokens = 16_000;
        }
        if (episodeFoldBatchSize < 2) {
            episodeFoldBatchSize = 4;
        }
        if (maxToolResultContextChars < 500) {
            maxToolResultContextChars = 4_000;
        }
    }

    private static double normalizeRatio(double value, double fallback) {
        return Double.isFinite(value) && value > 0.0 && value < 1.0 ? value : fallback;
    }

    public Duration resolveCancelPollInterval() {
        return Duration.ofMillis(Math.max(20L, cancelPollIntervalMillis));
    }

    public static LlmProperties defaults() {
        return new LlmProperties(
                48_000L, 0.75, 0.55, 0.25, 20_000L, 0.08, 4_000L, 1_000L, 16_000, 4, 4_000, true);
    }
}
