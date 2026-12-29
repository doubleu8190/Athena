package com.athena.eval.grader;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.enums.EvalCaseKind;
import com.athena.graph.projection.ToolCallAuditEntity;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

class LlmJudgeGraderPromptTest {

    @Test
    void buildJudgePromptTruncatesLongTranscriptAndToolPayloads() {
        String longText = "x".repeat(5_000);
        ToolCallAuditEntity toolCall = new ToolCallAuditEntity();
        toolCall.setFunctionName("search_docs");
        toolCall.setStatus("COMPLETED");
        toolCall.setProposedArguments(Map.of("query", longText));
        toolCall.setOutputText("TOOL_OUTPUT_UNIQUE_MARKER_" + longText);

        EvalCasePayload payload =
                new EvalCasePayload(
                        null,
                        "case_prompt",
                        "Prompt truncation",
                        null,
                        null,
                        EvalCaseKind.CONVERSATION,
                        null,
                        ContextSetup.EMPTY,
                        List.of(EvalTurn.user("hello")),
                        List.of(),
                        ApprovalPolicy.EMPTY,
                        List.of());
        TrialEvidence evidence =
                new TrialEvidence(
                        "etrial_1",
                        List.of("hello"),
                        "final answer",
                        List.of(toolCall),
                        10L,
                        1,
                        1,
                        payload,
                        null,
                        null,
                        null,
                        List.of(new TrialTranscriptMessage("user", longText)));

        String prompt = LlmJudgeGrader.buildJudgePrompt(evidence, "check quality", null, false);

        assertThat(prompt).contains("...[已截断]");
        assertThat(prompt).contains("search_docs [status=COMPLETED]");
        assertThat(prompt).contains("TOOL_OUTPUT_UNIQUE_MARKER_");
        assertThat(prompt.length()).isLessThan(10_000);
    }
}
