package com.athena.eval.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.eval.model.EvalCaseModels.ToolMockMatch;
import com.athena.eval.model.EvalCaseModels.ToolMockResponse;
import com.athena.eval.model.EvalCaseModels.ToolMockRule;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.run.worker.ToolExecutionBridge.ToolInterceptTarget;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EvalToolMockDecoratorTest {

    @Test
    void frozenRegexMockReturnsMarkedResultOnlyForMatchingArguments() {
        var decorator =
                new EvalToolMockDecorator(
                        List.of(
                                new ToolMockRule(
                                        "ticket_create",
                                        new ToolMockMatch(
                                                null,
                                                Map.of("order_id", "ORD-[0-9]+", "reason", "退款")),
                                        new ToolMockResponse("success", "TCK-1", null))));

        var mocked =
                decorator.match(
                        "ticket_create",
                        Map.of("order_id", "ORD-9021", "reason", "我要申请退款"));
        assertThat(mocked).isNotNull();
        assertThat(mocked.mocked()).isTrue();
        assertThat(mocked.success()).isTrue();
        assertThat(mocked.outputText()).isEqualTo("TCK-1");
        assertThat(
                        decorator.match(
                                "ticket_create",
                                Map.of("order_id", "other", "reason", "我要申请退款")))
                .isNull();
    }

    @Test
    void argsMatchUsesSubsetSemanticsAndNumericEquivalence() {
        var decorator =
                new EvalToolMockDecorator(
                        List.of(
                                new ToolMockRule(
                                        "order_query",
                                        new ToolMockMatch(
                                                Map.of(
                                                        "order_id", "ORD-1",
                                                        "count", 2,
                                                        "filter", Map.of("region", "cn")),
                                                null),
                                        new ToolMockResponse("success", "FOUND", null))));

        var matched =
                decorator.match(
                        "order_query",
                        Map.of(
                                "order_id", "ORD-1",
                                "count", 2L,
                                "extra", "ignored",
                                "filter", Map.of("region", "cn", "currency", "CNY")));
        assertThat(matched).isNotNull();
        assertThat(matched.outputText()).isEqualTo("FOUND");

        var matchedDouble =
                decorator.match(
                        "order_query",
                        Map.of(
                                "order_id", "ORD-1",
                                "count", 2.0,
                                "filter", Map.of("region", "cn")));
        assertThat(matchedDouble).isNotNull();
        assertThat(matchedDouble.outputText()).isEqualTo("FOUND");

        assertThat(
                        decorator.match(
                                "order_query",
                                Map.of("order_id", "ORD-1", "count", 2)))
                .isNull();
        assertThat(
                        decorator.match(
                                "order_query",
                                Map.of(
                                        "order_id", "ORD-1",
                                        "count", 3,
                                        "filter", Map.of("region", "cn"))))
                .isNull();
    }

    @Test
    void firstMatchWinsAndNullMatchActsAsFallback() {
        var decorator =
                new EvalToolMockDecorator(
                        List.of(
                                new ToolMockRule(
                                        "order_query",
                                        new ToolMockMatch(Map.of("order_id", "ORD-1"), null),
                                        new ToolMockResponse("success", "ORDER_1_DETAIL", null)),
                                new ToolMockRule(
                                        "order_query",
                                        null,
                                        new ToolMockResponse("error", "not_found", "ORD_404"))));

        var specific = decorator.match("order_query", Map.of("order_id", "ORD-1", "verbose", true));
        assertThat(specific).isNotNull();
        assertThat(specific.success()).isTrue();
        assertThat(specific.outputText()).isEqualTo("ORDER_1_DETAIL");

        var fallback = decorator.match("order_query", Map.of("order_id", "ORD-999"));
        assertThat(fallback).isNotNull();
        assertThat(fallback.mocked()).isTrue();
        assertThat(fallback.success()).isFalse();
        assertThat(fallback.errorCode()).isEqualTo("ORD_404");
        assertThat(fallback.outputText()).isEqualTo("not_found");
    }

    @Test
    void malformedMatchingRuleFailsAtConstruction() {
        assertThatThrownBy(
                        () ->
                                new EvalToolMockDecorator(
                                        List.of(
                                                new ToolMockRule(
                                                        "ticket_create",
                                                        new ToolMockMatch(
                                                                null, Map.of("order_id", "[invalid")),
                                                        new ToolMockResponse("success", "TCK-1", null)))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("eval_tool_mock_match_invalid");

        assertThatThrownBy(
                        () ->
                                new EvalToolMockDecorator(
                                        List.of(new ToolMockRule("ticket_create", null, null))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("eval_tool_mock_response_required");

        assertThatThrownBy(
                        () ->
                                new EvalToolMockDecorator(
                                        List.of(
                                                new ToolMockRule(
                                                        "ticket_create",
                                                        null,
                                                        new ToolMockResponse("unknown", "x", null)))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("eval_tool_mock_status_invalid");
    }

    @Test
    void enforcesLayeredToolExecutionModesWithFailClosedDefaults() {
        var mockOnly = new EvalToolMockDecorator(
                List.of(
                        new ToolMockRule(
                                "mcp__crm_create",
                                null,
                                new ToolMockResponse("success", "{\"ok\":true}", null))),
                "MOCK_EXTERNAL");

        assertThat(mockOnly.intercept("knowledge_search", Map.of("query", "x"), ToolInterceptTarget.BUILTIN))
                .isNull();
        assertThat(mockOnly.intercept(
                "mcp__crm_create", Map.of(), new ToolInterceptTarget(true, "WRITE")).mocked())
                .isTrue();

        ToolExecutionResult blockedRead = mockOnly.intercept(
                "mcp__crm_get", Map.of(), new ToolInterceptTarget(true, "READ_ONLY"));
        assertThat(blockedRead).isNotNull();
        assertThat(blockedRead.success()).isFalse();
        assertThat(blockedRead.mocked()).isFalse();
        assertThat(blockedRead.errorCode()).isEqualTo("eval_tool_execution_blocked");

        var readOnlyLive = new EvalToolMockDecorator(List.of(), "READ_ONLY_LIVE");
        assertThat(readOnlyLive.intercept(
                "mcp__crm_get", Map.of(), new ToolInterceptTarget(true, "READ_ONLY")))
                .isNull();
        assertThat(readOnlyLive.intercept(
                "mcp__crm_create", Map.of(), new ToolInterceptTarget(true, "WRITE")).errorCode())
                .isEqualTo("eval_tool_execution_blocked");
        assertThat(readOnlyLive.intercept(
                "mcp__crm_unknown", Map.of(), new ToolInterceptTarget(true, "UNKNOWN")).errorCode())
                .isEqualTo("eval_tool_execution_blocked");

        var liveWithMock = new EvalToolMockDecorator(List.of(), "LIVE_WITH_MOCK");
        assertThat(liveWithMock.intercept(
                "mcp__crm_create", Map.of(), new ToolInterceptTarget(true, "WRITE")))
                .isNull();
    }
}
