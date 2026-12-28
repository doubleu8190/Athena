package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 审批工单超时与升级配置切片。
 *
 * @param maxEscalations          单个工单允许的最大自动升级次数，最小为 1。
 * @param escalationExtendSeconds 每次自动升级延长的审批超时时间（秒），最小为 60。
 */
@ConfigurationProperties(prefix = "athena.approval")
public record ApprovalProperties(
        @DefaultValue("1") int maxEscalations,
        @DefaultValue("3600") long escalationExtendSeconds) {

    public ApprovalProperties {
        maxEscalations = Math.max(1, maxEscalations);
        escalationExtendSeconds = Math.max(60L, escalationExtendSeconds);
    }

    /**
     * 返回用于边界装配的默认审批配置。
     */
    public static ApprovalProperties defaults() {
        return new ApprovalProperties(1, 3600L);
    }
}
