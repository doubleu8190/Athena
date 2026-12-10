package com.athena.eval.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class GraderEvidenceTest {

    private final ObjectMapper mapper = JacksonConfig.sharedJsonMapper();

    @Test
    void emptySerializesToEmptyJsonObject() throws Exception {
        String json = mapper.writeValueAsString(GraderEvidence.EMPTY);
        assertEquals("{}", json);

        GraderEvidence restored = mapper.readValue("{}", GraderEvidence.class);
        assertEquals(GraderEvidence.EMPTY, restored);
        assertFalse(restored.hasGraderError());
        assertEquals(0, restored.safeInputTokens());
        assertEquals(0, restored.safeOutputTokens());
    }

    @Test
    void ruleEvidencesSerializeOnlyRelevantSnakeCaseFields() throws Exception {
        GraderEvidence kw = GraderEvidence.keywords(List.of("退货"), List.of("15天"));
        JsonNode kwNode = mapper.readTree(mapper.writeValueAsString(kw));
        assertEquals(2, kwNode.size());
        assertEquals("退货", kwNode.get("matched").get(0).asText());
        assertEquals("15天", kwNode.get("missing").get(0).asText());
        assertEquals(kw, mapper.readValue(kwNode.toString(), GraderEvidence.class));

        GraderEvidence tool = GraderEvidence.toolCalls("knowledge_search", 2L);
        JsonNode toolNode = mapper.readTree(mapper.writeValueAsString(tool));
        assertEquals(2, toolNode.size());
        assertEquals("knowledge_search", toolNode.get("tool_name").asText());
        assertEquals(2L, toolNode.get("actual_calls").asLong());
        assertEquals(tool, mapper.readValue(toolNode.toString(), GraderEvidence.class));

        GraderEvidence latency = GraderEvidence.latency(1200L, 2000L);
        JsonNode latencyNode = mapper.readTree(mapper.writeValueAsString(latency));
        assertEquals(2, latencyNode.size());
        assertEquals(1200L, latencyNode.get("latency_ms").asLong());
        assertEquals(2000L, latencyNode.get("max_ms").asLong());
        assertEquals(latency, mapper.readValue(latencyNode.toString(), GraderEvidence.class));
    }

    @Test
    void llmJudgeAndErrorRoundTripAndIgnoreUnknownFields() throws Exception {
        GraderEvidence judge =
                GraderEvidence.llmJudge(
                        120, 45, 0.7, List.of("引用准确", Map.of("turn", 1)));
        String judgeJson = mapper.writeValueAsString(judge);
        JsonNode judgeNode = mapper.readTree(judgeJson);
        assertEquals(4, judgeNode.size());
        assertEquals(120, judgeNode.get("input_tokens").asInt());
        assertEquals(45, judgeNode.get("output_tokens").asInt());
        assertEquals(0.7, judgeNode.get("pass_threshold").asDouble());
        assertEquals(2, judgeNode.get("judge_evidence").size());

        GraderEvidence restoredJudge = mapper.readValue(judgeJson, GraderEvidence.class);
        assertEquals(judge, restoredJudge);
        assertFalse(restoredJudge.hasGraderError());
        assertEquals(120, restoredJudge.safeInputTokens());
        assertEquals(45, restoredJudge.safeOutputTokens());

        GraderEvidence err = GraderEvidence.llmJudgeError(10, 2, "IllegalStateException");
        String errJson = mapper.writeValueAsString(err);
        String withExtra = errJson.substring(0, errJson.length() - 1) + ",\"legacy_field\":1}";
        GraderEvidence restoredErr = mapper.readValue(withExtra, GraderEvidence.class);
        assertTrue(restoredErr.hasGraderError());
        assertEquals("IllegalStateException", restoredErr.error());
        assertEquals(10, restoredErr.safeInputTokens());
        assertEquals(2, restoredErr.safeOutputTokens());
    }
}
