package com.athena.tool.runtime;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.config.properties.ToolProperties;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.web.DomainException;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ToolRetryPolicyTest {

    @Test
    void enforcesReadOnlySafetyBoundaryForBuiltinAndMcpTools() {
        ToolRetryPolicy policy = ToolRetryPolicy.from(ToolProperties.defaults());

        assertTrue(policy.isRetryableReadOnlyBuiltin("knowledge_search"));
        assertTrue(policy.isRetryableReadOnlyBuiltin("memory_search"));
        assertFalse(policy.isRetryableReadOnlyBuiltin("memory_save"));
        assertFalse(policy.isRetryableReadOnlyBuiltin("sandbox_execute"));
        assertFalse(policy.isRetryableReadOnlyBuiltin("skill_execute"));

        McpToolEntity readOnly = new McpToolEntity();
        readOnly.setSideEffectLevel(ToolSideEffectLevel.READ_ONLY);
        assertTrue(policy.isRetryableMcpTool(readOnly));

        McpToolEntity write = new McpToolEntity();
        write.setSideEffectLevel(ToolSideEffectLevel.WRITE);
        assertFalse(policy.isRetryableMcpTool(write));

        McpToolEntity idempotentWrite = new McpToolEntity();
        idempotentWrite.setSideEffectLevel(ToolSideEffectLevel.WRITE);
        idempotentWrite.setSupportsIdempotencyKey(true);
        assertTrue(policy.isRetryableMcpTool(idempotentWrite));

        McpToolEntity unknown = new McpToolEntity();
        unknown.setSideEffectLevel(ToolSideEffectLevel.UNKNOWN);
        assertFalse(policy.isRetryableMcpTool(unknown));

        assertFalse(policy.isRetryableMcpTool(null));
    }

    @Test
    void classifiesTransientExceptionsAndErrorCodes() {
        ToolRetryPolicy policy = ToolRetryPolicy.defaults();

        assertTrue(policy.isTransientErrorCode("mcp_tool_timeout"));
        assertTrue(policy.isTransientErrorCode("mcp_tool_transient_failed"));
        assertTrue(policy.isTransientErrorCode("knowledge_search_unavailable"));
        assertFalse(policy.isTransientErrorCode("mcp_access_denied"));
        assertFalse(policy.isTransientErrorCode("mcp_tool_error"));

        assertTrue(policy.isTransientException(new SocketTimeoutException("read timed out")));
        assertTrue(policy.isTransientException(new ConnectException("Connection refused")));
        assertTrue(policy.isTransientException(new IOException("Connection reset")));
        assertFalse(policy.isTransientException(new FileNotFoundException("missing")));
        assertTrue(
                policy.isTransientException(
                        new DomainException(HttpStatus.BAD_GATEWAY, "mcp_tool_transient_failed")));
        assertFalse(
                policy.isTransientException(
                        new DomainException(HttpStatus.BAD_GATEWAY, "mcp_access_denied")));
    }

    @Test
    void computesExponentialBackoffWithJitterAndBudgetCap() {
        ToolRetryPolicy policy = new ToolRetryPolicy(2, 300L, 2000L, 30000L, 2, 3);

        assertEquals(300L, policy.computeBackoffMs(0, 5000L, () -> 0.5));
        assertEquals(600L, policy.computeBackoffMs(1, 5000L, () -> 0.5));
        assertEquals(225L, policy.computeBackoffMs(0, 5000L, () -> 0.0));
        assertEquals(375L, policy.computeBackoffMs(0, 5000L, () -> 1.0));
        assertEquals(150L, policy.computeBackoffMs(1, 150L, () -> 0.5));
        assertEquals(0L, policy.computeBackoffMs(0, 0L, () -> 0.5));
    }

    @Test
    void enrichesOutcomeAndFormatsStructuredErrorForLlm() {
        Map<String, Object> enriched =
                ToolRetryPolicy.enrichOutcomeWithRetryMetadata(
                        Map.of("status", "error", "summary", "timeout"), 3, true, false);
        assertEquals(3, enriched.get("attempts"));
        assertEquals(true, enriched.get("retried"));
        assertEquals(true, enriched.get("retryable"));
        assertEquals(false, enriched.get("circuit_broken"));

        String transientText =
                ToolRetryPolicy.formatStructuredErrorForLlm(
                        "mcp_tool_timeout", "MCP 工具调用失败。", 3, true, false);
        assertTrue(transientText.contains("MCP 工具调用失败。"));
        assertTrue(transientText.contains("[error_code=mcp_tool_timeout, retryable=true, attempts=3]"));
        assertTrue(transientText.contains("已自动重试 3 次"));

        String circuitText =
                ToolRetryPolicy.formatStructuredErrorForLlm(
                        "tool_retry_circuit_open", "工具已熔断", 1, false, true);
        assertTrue(circuitText.contains("circuit_broken=true"));
        assertTrue(circuitText.contains("触发失败熔断保护"));
    }
}
