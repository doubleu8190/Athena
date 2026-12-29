package com.athena.tool.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.properties.ToolProperties;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import java.net.SocketTimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ToolRetryExecutorTest {

    private ToolRetryExecutor retryExecutor;

    @BeforeEach
    void setUp() {
        retryExecutor = new ToolRetryExecutor(ToolProperties.defaults());
        retryExecutor.setRetryPolicyForTest(new ToolRetryPolicy(2, 1L, 5L, 10_000L, 2, 3));
    }

    @Test
    void retriesTransientErrorAndSucceedsWithRetryMetadata() {
        AtomicInteger calls = new AtomicInteger(0);
        ToolRetryExecutor.RetryOptions options = new ToolRetryExecutor.RetryOptions(
                true,
                false,
                "tool_transient_error",
                "临时不可用",
                "tool_execution_failed",
                "执行失败");
        ToolExecutionResult result =
                retryExecutor.execute(
                        options,
                        timeout -> {
                            if (calls.incrementAndGet() < 2) {
                                throw new SocketTimeoutException("read timed out");
                            }
                            return ToolExecutionResult.ok("ok", java.util.Map.of("status", "ok"));
                        });
        assertTrue(result.success());
        assertEquals(2, result.outcome().get("attempts"));
        assertEquals(true, result.outcome().get("retried"));
    }

    @Test
    void respectsCatchNonTransientExceptionsFlag() {
        ToolRetryExecutor.RetryOptions rethrowOptions = new ToolRetryExecutor.RetryOptions(
                true,
                false,
                "tool_transient_error",
                "临时不可用",
                "tool_execution_failed",
                "执行失败");
        assertThrows(
                IllegalStateException.class,
                () ->
                        retryExecutor.execute(
                                rethrowOptions,
                                timeout -> {
                                    throw new IllegalStateException("bug");
                                }));

        ToolRetryExecutor.RetryOptions catchOptions = new ToolRetryExecutor.RetryOptions(
                true,
                true,
                "mcp_tool_transient_failed",
                "MCP 工具调用失败。",
                "mcp_call_failed",
                "MCP 工具调用失败。");
        ToolExecutionResult caught =
                retryExecutor.execute(
                        catchOptions,
                        timeout -> {
                            throw new IllegalStateException("mcp bug");
                        });
        assertFalse(caught.success());
        assertEquals("mcp_call_failed", caught.errorCode());
        assertEquals(1, caught.outcome().get("attempts"));
    }

    @Test
    void doesNotInvokeAgainWhenBackoffExhaustsTotalBudgetWithRealSleep() {
        retryExecutor.setRetryPolicyForTest(new ToolRetryPolicy(2, 1500L, 2000L, 1000L, 2, 3));

        AtomicInteger calls = new AtomicInteger(0);
        ToolRetryExecutor.RetryOptions options = new ToolRetryExecutor.RetryOptions(
                true,
                false,
                "tool_transient_error",
                "临时不可用",
                "tool_execution_failed",
                "执行失败");
        ToolExecutionResult result =
                retryExecutor.execute(
                        options,
                        timeout -> {
                            calls.incrementAndGet();
                            return ToolExecutionResult.error("mcp_tool_timeout", "调用超时");
                        });

        assertFalse(result.success());
        assertEquals("mcp_tool_timeout", result.errorCode());
        assertEquals(1, calls.get());
        assertEquals(1, result.outcome().get("attempts"));
        assertEquals(false, result.outcome().get("retried"));
        assertEquals(true, result.outcome().get("retryable"));
    }

    @Test
    void doesNotInvokeAgainWhenBudgetExpiresDuringBackoffSleep() {
        AtomicInteger clockReads = new AtomicInteger(0);
        retryExecutor.setNanoTimeSourceForTest(
                () -> clockReads.incrementAndGet() <= 3 ? 1_000_000_000L : 2_500_000_000L);
        retryExecutor.setRetryPolicyForTest(new ToolRetryPolicy(2, 1L, 5L, 1000L, 2, 3));

        AtomicInteger calls = new AtomicInteger(0);
        ToolRetryExecutor.RetryOptions options = new ToolRetryExecutor.RetryOptions(
                true,
                false,
                "tool_transient_error",
                "临时不可用",
                "tool_execution_failed",
                "执行失败");
        ToolExecutionResult result =
                retryExecutor.execute(
                        options,
                        timeout -> {
                            calls.incrementAndGet();
                            return ToolExecutionResult.error("tool_transient_error", "首次瞬态失败");
                        });

        assertFalse(result.success());
        assertEquals("tool_transient_error", result.errorCode());
        assertEquals(1, calls.get());
        assertEquals(1, result.outcome().get("attempts"));
        assertEquals(false, result.outcome().get("retried"));
        assertEquals(true, result.outcome().get("retryable"));
    }
}
