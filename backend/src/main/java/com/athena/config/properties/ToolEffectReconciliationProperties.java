package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 工具副作用账本对账后台任务与默认确认文案配置。 */
@ConfigurationProperties(prefix = "athena.workers.tool-effect-reconciliation")
public record ToolEffectReconciliationProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("5") long intervalSeconds,
        @DefaultValue("5") long initialDelaySeconds,
        @DefaultValue("人工对账确认外部副作用已完成。") String defaultConfirmedText) {

    public ToolEffectReconciliationProperties {
        intervalSeconds = Math.max(1L, intervalSeconds);
        initialDelaySeconds = Math.max(0L, initialDelaySeconds);
        if (defaultConfirmedText == null || defaultConfirmedText.isBlank()) {
            throw new IllegalArgumentException("defaultConfirmedText must not be blank");
        }
    }
}
