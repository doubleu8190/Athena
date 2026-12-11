package com.athena.tool.runtime;

import com.athena.config.AthenaProperties;
import com.athena.config.AthenaProperties.RetryProperties;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.tool.model.ToolModels;
import com.athena.web.DomainException;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeoutException;
import java.util.function.DoubleSupplier;

/**
 * 工具调用失败重试策略、瞬态错误判定、观测性元数据丰富与结构化 LLM 错误格式化。
 */
public final class ToolRetryPolicy {

    private static final Set<String> RETRYABLE_READ_ONLY_BUILTINS =
            Set.of("knowledge_search", "memory_search");

    private static final Set<String> TRANSIENT_ERROR_CODES =
            Set.of(
                    "mcp_tool_timeout",
                    "mcp_tool_transient_failed",
                    "knowledge_search_unavailable",
                    "memory_service_unavailable",
                    "tool_transient_error");

    private static final Set<String> VALIDATION_ERROR_CODES =
            Set.of(
                    "tool_arguments_invalid",
                    "tool_arguments_schema_invalid",
                    "tool_arguments_malformed");

    private static final Set<String> NON_RETRYABLE_ACCESS_OR_POLICY_CODES =
            Set.of(
                    "mcp_access_denied",
                    "mcp_redirect_rejected",
                    "tool_unavailable",
                    "tool_permission_denied",
                    "eval_tool_execution_blocked",
                    "sandbox_approval_hash_mismatch");

    private final int maxRetries;
    private final long initialBackoffMs;
    private final long maxBackoffMs;
    private final long totalTimeoutMs;
    private final int sameArgsCircuitLimit;
    private final int sameToolCircuitLimit;

    public ToolRetryPolicy(
            int maxRetries,
            long initialBackoffMs,
            long maxBackoffMs,
            long totalTimeoutMs,
            int sameArgsCircuitLimit,
            int sameToolCircuitLimit) {
        this.maxRetries = Math.max(0, maxRetries);
        this.initialBackoffMs = Math.max(0L, initialBackoffMs);
        this.maxBackoffMs = Math.max(this.initialBackoffMs, maxBackoffMs);
        this.totalTimeoutMs = Math.max(1000L, totalTimeoutMs);
        this.sameArgsCircuitLimit = Math.max(1, sameArgsCircuitLimit);
        this.sameToolCircuitLimit = Math.max(1, sameToolCircuitLimit);
    }

    public static ToolRetryPolicy defaults() {
        return new ToolRetryPolicy(2, 300L, 2000L, 30000L, 2, 3);
    }

    public static ToolRetryPolicy from(AthenaProperties properties) {
        if (properties == null
                || properties.getTool() == null
                || properties.getTool().getRetry() == null) {
            return defaults();
        }
        RetryProperties cfg = properties.getTool().getRetry();
        return new ToolRetryPolicy(
                cfg.getMaxRetries(),
                cfg.getInitialBackoffMs(),
                cfg.getMaxBackoffMs(),
                cfg.getTotalTimeoutMs(),
                cfg.getSameArgsCircuitLimit(),
                cfg.getSameToolCircuitLimit());
    }

    public int maxRetries() {
        return maxRetries;
    }

    public long initialBackoffMs() {
        return initialBackoffMs;
    }

    public long maxBackoffMs() {
        return maxBackoffMs;
    }

    public long totalTimeoutMs() {
        return totalTimeoutMs;
    }

    public int sameArgsCircuitLimit() {
        return sameArgsCircuitLimit;
    }

    public int sameToolCircuitLimit() {
        return sameToolCircuitLimit;
    }

    /**
     * 仅允许只读内置检索工具自动重试（写记忆、沙盒、技能脚本不自动重试）。
     */
    public boolean isRetryableReadOnlyBuiltin(String modelName) {
        return modelName != null && RETRYABLE_READ_ONLY_BUILTINS.contains(modelName);
    }

    /**
     * Fail-Closed：仅当外部 MCP 显式标注为 READ_ONLY 时允许服务端自动重试。
     */
    public boolean isRetryableMcpTool(McpToolEntity tool) {
        return tool != null
                && ToolModels.SIDE_EFFECT_READ_ONLY.equals(
                        ToolModels.normalizeSideEffectLevel(tool.getSideEffectLevel()));
    }

    public boolean isTransientErrorCode(String errorCode) {
        return errorCode != null && TRANSIENT_ERROR_CODES.contains(errorCode);
    }

    public boolean isTransientException(Throwable ex) {
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            if (cur instanceof DomainException de) {
                return isTransientErrorCode(de.getCode());
            }
            if (cur instanceof TimeoutException
                    || cur instanceof SocketTimeoutException
                    || cur instanceof ConnectException) {
                return true;
            }
            if (cur instanceof IOException && !(cur instanceof FileNotFoundException)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 计算第 retryIndex 次重试（从 0 开始）的退避等待毫秒数，叠加 ±25% 随机抖动并受剩余总预算封顶。
     */
    public long computeBackoffMs(int retryIndex, long remainingBudgetMs) {
        return computeBackoffMs(
                retryIndex, remainingBudgetMs, () -> ThreadLocalRandom.current().nextDouble());
    }

    long computeBackoffMs(int retryIndex, long remainingBudgetMs, DoubleSupplier randomUnit) {
        if (remainingBudgetMs <= 0L || initialBackoffMs <= 0L) {
            return 0L;
        }
        int shift = Math.min(Math.max(0, retryIndex), 10);
        long base = Math.min(maxBackoffMs, initialBackoffMs * (1L << shift));
        double unit = randomUnit != null ? Math.max(0.0, Math.min(1.0, randomUnit.getAsDouble())) : 0.5;
        double jitterFactor = 0.75 + unit * 0.5;
        long jittered = Math.round(base * jitterFactor);
        return Math.max(0L, Math.min(remainingBudgetMs, Math.min(maxBackoffMs, jittered)));
    }

    /**
     * 在既有 outcome JSONB Map 中补充重试与熔断可观测性字段（不改表结构）。
     */
    public static Map<String, Object> enrichOutcomeWithRetryMetadata(
            Map<String, Object> outcome, int attempts, boolean retryable, boolean circuitBroken) {
        Map<String, Object> enriched =
                outcome != null ? new LinkedHashMap<>(outcome) : new LinkedHashMap<>();
        int normalizedAttempts = Math.max(1, attempts);
        enriched.put("attempts", normalizedAttempts);
        enriched.put("retried", normalizedAttempts > 1);
        enriched.put("retryable", retryable);
        enriched.put("circuit_broken", circuitBroken);
        return Collections.unmodifiableMap(enriched);
    }

    /**
     * 格式化返回给模型的结构化错误提示：保留原始错误信息，附加结构化状态标签与行动建议。
     */
    public static String formatStructuredErrorForLlm(
            String errorCode,
            String baseMessage,
            int attempts,
            boolean retryable,
            boolean circuitBroken) {
        String code = (errorCode != null && !errorCode.isBlank()) ? errorCode : "tool_error";
        String rawMsg =
                (baseMessage != null && !baseMessage.isBlank()) ? baseMessage.trim() : "工具调用失败。";
        int normalizedAttempts = Math.max(1, attempts);

        StringBuilder meta = new StringBuilder();
        meta.append("[error_code=")
                .append(code)
                .append(", retryable=")
                .append(retryable)
                .append(", attempts=")
                .append(normalizedAttempts);
        if (circuitBroken) {
            meta.append(", circuit_broken=true");
        }
        meta.append("]");

        String guidance;
        if (circuitBroken || "tool_retry_circuit_open".equals(code)) {
            guidance = "建议：该工具已触发失败熔断保护，请停止重复调用该工具，直接基于已有信息向用户说明限制或改用其他可用工具。";
        } else if (VALIDATION_ERROR_CODES.contains(code)) {
            guidance = "建议：工具入参校验未通过，请严格对照工具参数 Schema 修正参数后再重试。";
        } else if (NON_RETRYABLE_ACCESS_OR_POLICY_CODES.contains(code)) {
            guidance = "建议：当前权限、安全策略或配置限制导致不可调用，请勿重复尝试，直接向用户说明原因。";
        } else if (retryable) {
            guidance =
                    normalizedAttempts > 1
                            ? "建议：后端已自动重试 "
                                    + normalizedAttempts
                                    + " 次仍未恢复（瞬态故障或超时），请勿继续重复相同调用，可改用其他工具或向用户说明情况。"
                            : "建议：发生瞬态故障或超时，如工具非只读未自动重试，请谨慎确认后决定是否重试或向用户说明。";
        } else {
            guidance = "建议：工具返回业务或执行错误，请检查入参语义是否准确，避免使用完全相同的参数重复调用。";
        }

        return rawMsg + "\n" + meta + " " + guidance;
    }
}
