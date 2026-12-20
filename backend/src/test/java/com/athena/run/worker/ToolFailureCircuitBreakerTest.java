package com.athena.run.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.run.worker.ToolFailureCircuitBreaker.TripReason;
import org.junit.jupiter.api.Test;

class ToolFailureCircuitBreakerTest {

    @Test
    void tripsOnRepeatedSameArgsEvenWhenJsonKeyOrderDiffers() {
        ToolFailureCircuitBreaker breaker = new ToolFailureCircuitBreaker(2, 3);

        assertTrue(breaker.checkTripped("mcp__crm_get", "{\"a\":1,\"b\":2}").isEmpty());
        breaker.recordFailure("mcp__crm_get", "{\"a\":1,\"b\":2}");
        assertTrue(breaker.checkTripped("mcp__crm_get", "{\"b\":2,\"a\":1}").isEmpty());

        breaker.recordFailure("mcp__crm_get", "{\"b\":2,\"a\":1}");
        var tripped = breaker.checkTripped("mcp__crm_get", "{\"a\":1,\"b\":2}");
        assertTrue(tripped.isPresent());
        assertEquals(TripReason.SAME_ARGS_REPEATED, tripped.get().reason());
        assertEquals(2, tripped.get().consecutiveFailures());

        // 更换参数在达到工具总阈值(3)前仍允许尝试
        assertTrue(breaker.checkTripped("mcp__crm_get", "{\"a\":9}").isEmpty());
    }

    @Test
    void disablesToolAfterThreeConsecutiveFailuresAndResetsOnSuccess() {
        ToolFailureCircuitBreaker breaker = new ToolFailureCircuitBreaker(2, 3);

        breaker.recordFailure("knowledge_search", "{\"query\":\"q1\"}");
        breaker.recordFailure("knowledge_search", "{\"query\":\"q2\"}");
        // 成功一次后连续失败计数清零
        breaker.recordSuccess("knowledge_search", "{\"query\":\"q3\"}");
        assertTrue(breaker.checkTripped("knowledge_search", "{\"query\":\"q1\"}").isEmpty());

        breaker.recordFailure("knowledge_search", "{\"query\":\"q4\"}");
        breaker.recordFailure("knowledge_search", "{\"query\":\"q5\"}");
        breaker.recordFailure("knowledge_search", "{\"query\":\"q6\"}");

        var tripped = breaker.checkTripped("knowledge_search", "{\"query\":\"q7\"}");
        assertTrue(tripped.isPresent());
        assertEquals(TripReason.TOOL_DISABLED, tripped.get().reason());
        assertEquals(3, tripped.get().consecutiveFailures());
    }

    @Test
    void disablesToolImmediatelyOnPermissionDenied() {
        ToolFailureCircuitBreaker breaker = new ToolFailureCircuitBreaker(2, 3);

        breaker.recordPermissionDenied("mcp__rec_get", "{\"application_id\":\"APP-1\"}");

        var tripped = breaker.checkTripped("mcp__rec_get", "{\"application_id\":\"APP-2\"}");
        assertTrue(tripped.isPresent());
        assertEquals(TripReason.TOOL_DISABLED, tripped.get().reason());
        assertEquals(3, tripped.get().consecutiveFailures());
    }
}
