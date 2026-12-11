package com.athena.eval.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.eval.model.EvalCaseModels.ToolMockMatch;
import com.athena.eval.model.EvalCaseModels.ToolMockResponse;
import com.athena.eval.model.EvalCaseModels.ToolMockRule;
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
                                        new ToolMockMatch(null, Map.of("order_id", "ORD-[0-9]+")),
                                        new ToolMockResponse("success", "TCK-1", null))));

        var mocked = decorator.match("ticket_create", Map.of("order_id", "ORD-9021"));
        assertThat(mocked.mocked()).isTrue();
        assertThat(mocked.success()).isTrue();
        assertThat(mocked.outputText()).isEqualTo("TCK-1");
        assertThat(decorator.match("ticket_create", Map.of("order_id", "other"))).isNull();
    }

    @Test
    void malformedMatchingRuleFailsBeforeRealToolExecution() {
        var decorator =
                new EvalToolMockDecorator(
                        List.of(
                                new ToolMockRule(
                                        "ticket_create",
                                        new ToolMockMatch(null, Map.of("order_id", "[invalid")),
                                        new ToolMockResponse("success", "TCK-1", null))));
        assertThatThrownBy(() -> decorator.match("ticket_create", Map.of("order_id", "ORD-1")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
