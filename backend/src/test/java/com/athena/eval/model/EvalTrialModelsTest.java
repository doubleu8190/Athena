package com.athena.eval.model;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.JacksonConfig;
import com.athena.eval.model.EvalTrialModels.InterruptDecision;
import com.athena.eval.model.EvalTrialModels.TrajectorySummary;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class EvalTrialModelsTest {

    private static final ObjectMapper JSONB = JacksonConfig.createJsonbMapper();

    @Test
    void emptyTrajectorySummarySerializesAsEmptyJsonObject() throws Exception {
        String json = JSONB.writeValueAsString(TrajectorySummary.EMPTY);
        assertThat(json).isEqualTo("{}");
        assertThat(JSONB.readValue(json, TrajectorySummary.class))
                .isEqualTo(TrajectorySummary.EMPTY);
    }

    @Test
    void roundTripsPopulatedTrajectorySummaryAndInterruptDecisions() throws Exception {
        TrajectorySummary summary =
                new TrajectorySummary(
                        List.of("web_search", "sandbox_execute"),
                        2,
                        1L,
                        2,
                        List.of(
                                InterruptDecision.inputAnswer("run_1", "req_1"),
                                InterruptDecision.approvalFailed("run_1", "call_1"),
                                InterruptDecision.toolApproval(
                                        "run_2", "call_2", "approve", "auto approved")));

        String json = JSONB.writeValueAsString(summary);
        assertThat(json)
                .contains(
                        "\"tool_names\":[\"web_search\",\"sandbox_execute\"]",
                        "\"tool_call_count\":2",
                        "\"mock_call_count\":1",
                        "\"turns_executed\":2",
                        "\"interrupt_decisions\"",
                        "\"input_request_id\":\"req_1\"",
                        "\"tool_call_id\":\"call_1\"",
                        "\"tool_call_id\":\"call_2\"",
                        "\"comment\":\"auto approved\"");

        assertThat(JSONB.readValue(json, TrajectorySummary.class)).isEqualTo(summary);
    }

    @Test
    void ignoresUnknownLegacyOrFutureFields() throws Exception {
        String raw =
                """
                {
                  "tool_names": ["kb_search"],
                  "tool_call_count": 1,
                  "mock_call_count": 0,
                  "turns_executed": 1,
                  "interrupt_decisions": [
                    {"run_id": "run_1", "tool_call_id": "call_1", "action": "reject", "extra": true}
                  ],
                  "hit_kb_doc_ids": ["doc_1"]
                }
                """;
        TrajectorySummary parsed = JSONB.readValue(raw, TrajectorySummary.class);
        assertThat(parsed.toolNames()).containsExactly("kb_search");
        assertThat(parsed.toolCallCount()).isEqualTo(1);
        assertThat(parsed.mockCallCount()).isEqualTo(0L);
        assertThat(parsed.turnsExecuted()).isEqualTo(1);
        assertThat(parsed.interruptDecisions())
                .containsExactly(new InterruptDecision("run_1", "call_1", null, "reject", null));
    }
}
