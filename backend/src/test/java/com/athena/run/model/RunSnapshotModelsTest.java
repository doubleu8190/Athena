package com.athena.run.model;


import com.athena.access.enums.VisibilityScope;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.JacksonConfig;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.run.model.RunSnapshotModels.RunSkillSnapshot;
import com.athena.run.model.RunSnapshotModels.RunToolSnapshot;
import com.athena.run.model.RunSnapshotModels.RunUsage;
import com.athena.run.model.RunSnapshotModels.SkillSnapshotItem;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RunSnapshotModelsTest {

    private final ObjectMapper mapper = JacksonConfig.sharedSnakeCaseMapper();

    @Test
    void modelSnapshotRoundTripsSnakeCaseAndIgnoresUnknownFields() throws Exception {
        ModelSnapshot original =
                new ModelSnapshot(
                        "llmprof_1",
                        "llmprov_1",
                        "openai_compatible",
                        LlmProtocol.CHAT_COMPLETIONS,
                        "GPT-4o",
                        "gpt-4o",
                        "通用",
                        true,
                        2,
                        128_000,
                        TokenizerEncoding.O200K_BASE,
                        true,
                        true,
                        false,
                        4096,
                        60,
                        300,
                        4,
                        0.2);

        String json = mapper.writeValueAsString(original);
        JsonNode node = mapper.readTree(json);
        assertEquals("llmprof_1", node.get("id").asText());
        assertEquals("llmprov_1", node.get("provider_id").asText());
        assertEquals("openai_compatible", node.get("driver_key").asText());
        assertEquals("chat_completions", node.get("protocol").asText());
        assertEquals("通用", node.get("scenario_label").asText());
        assertTrue(node.get("supports_vision").asBoolean());
        assertEquals(128_000, node.get("context_window_tokens").asInt());
        assertEquals("o200k_base", node.get("tokenizer_encoding").asText());
        assertEquals(4096, node.get("max_output_tokens").asInt());

        String withExtra =
                """
                {
                  "id": "llmprof_1",
                  "provider_id": "llmprov_1",
                  "driver_key": "openai_compatible",
                  "protocol": "chat_completions",
                  "name": "GPT-4o",
                  "model": "gpt-4o",
                  "scenario_label": "通用",
                  "supports_vision": true,
                  "version": 2,
                  "context_window_tokens": 128000,
                  "tokenizer_encoding": "o200k_base",
                  "supports_stream": true,
                  "supports_tools": true,
                  "supports_parallel_tool_calls": false,
                  "max_output_tokens": 4096,
                  "request_timeout_seconds": 60,
                  "execution_timeout_seconds": 300,
                  "max_concurrency": 4,
                  "temperature": 0.2,
                  "legacy_extra_field": "ignored"
                }
                """;
        ModelSnapshot restored = mapper.readValue(withExtra, ModelSnapshot.class);
        assertEquals(original, restored);
    }

    @Test
    void runSkillSnapshotRoundTripsSnakeCaseAndIgnoresUnknownFields() throws Exception {
        RunSkillSnapshot original =
                new RunSkillSnapshot(
                        1,
                        List.of("skill_1"),
                        List.of(
                                new SkillSnapshotItem(
                                        "skill_1",
                                        "hr-audit",
                                        "HR审计",
                                        "月度合规审计",
                                        VisibilityScope.COMPANY,
                                        "ver_1",
                                        "v1",
                                        true)));

        String json = mapper.writeValueAsString(original);
        JsonNode node = mapper.readTree(json);
        assertEquals(1, node.get("version").asInt());
        assertEquals("skill_1", node.get("selected_skill_ids").get(0).asText());
        assertEquals("hr-audit", node.get("skills").get(0).get("slug").asText());
        assertEquals("ver_1", node.get("skills").get(0).get("version_id").asText());
        assertTrue(node.get("skills").get(0).get("requires_approval").asBoolean());

        String withExtra =
                """
                {
                  "version": 1,
                  "selected_skill_ids": ["skill_1"],
                  "skills": [
                    {
                      "skill_id": "skill_1",
                      "slug": "hr-audit",
                      "name": "HR审计",
                      "description": "月度合规审计",
                      "scope": "company",
                      "version_id": "ver_1",
                      "version_label": "v1",
                      "requires_approval": true,
                      "unknown_nested": 123
                    }
                  ],
                  "unknown_top": true
                }
                """;
        RunSkillSnapshot restored = mapper.readValue(withExtra, RunSkillSnapshot.class);
        assertEquals(original, restored);
    }

    @Test
    void runToolSnapshotRoundTripsAndOmitsNullFields() throws Exception {
        RunToolSnapshot original =
                new RunToolSnapshot(List.of("builtin_knowledge_search"), 2, "查询行业数据");

        String json = mapper.writeValueAsString(original);
        JsonNode node = mapper.readTree(json);
        assertEquals("builtin_knowledge_search", node.get("allowed_tool_ids").get(0).asText());
        assertEquals(2, node.get("task_index").asInt());
        assertEquals("查询行业数据", node.get("task_summary").asText());

        RunToolSnapshot partial = new RunToolSnapshot(null, 1, "仅任务摘要");
        JsonNode partialNode = mapper.readTree(mapper.writeValueAsString(partial));
        assertFalse(partialNode.has("allowed_tool_ids"));
        assertEquals(1, partialNode.get("task_index").asInt());

        RunToolSnapshot restored =
                mapper.readValue(
                        "{\"allowed_tool_ids\":[\"builtin_knowledge_search\"],\"task_index\":2,\"task_summary\":\"查询行业数据\",\"extra\":\"ok\"}",
                        RunToolSnapshot.class);
        assertEquals(original, restored);
    }

    @Test
    void runUsageRoundTripsAndSerializesEmptyAsEmptyJsonObject() throws Exception {
        assertTrue(RunUsage.EMPTY.isEmpty());
        assertEquals("{}", mapper.writeValueAsString(RunUsage.EMPTY));

        RunUsage deserializedEmpty = mapper.readValue("{}", RunUsage.class);
        assertTrue(deserializedEmpty.isEmpty());
        assertNull(deserializedEmpty.inputTokens());
        assertNull(deserializedEmpty.complete());

        RunUsage usage = RunUsage.of(100L, 40L, true);
        assertFalse(usage.isEmpty());
        String json = mapper.writeValueAsString(usage);
        JsonNode node = mapper.readTree(json);
        assertEquals(100L, node.get("input_tokens").asLong());
        assertEquals(40L, node.get("output_tokens").asLong());
        assertEquals(140L, node.get("total_tokens").asLong());
        assertTrue(node.get("complete").asBoolean());
        assertEquals(0, node.get("attempts").size());
        assertFalse(node.has("answer_tokens"));
        assertFalse(node.has("compression_tokens"));
        assertFalse(node.has("cached_input_tokens"));
        assertFalse(node.has("empty"));

        RunUsage withCached = RunUsage.of(100L, 40L, 80L, true);
        String withCachedJson = mapper.writeValueAsString(withCached);
        JsonNode withCachedNode = mapper.readTree(withCachedJson);
        assertEquals(80L, withCachedNode.get("cached_input_tokens").asLong());
        RunUsage restoredCached = mapper.readValue(withCachedJson, RunUsage.class);
        assertEquals(withCached, restoredCached);

        RunUsage full =
                new RunUsage(
                        200L,
                        80L,
                        280L,
                        false,
                        List.of(Map.of("round", 1, "tokens", 280)),
                        60L,
                        20L);
        RunUsage restored = mapper.readValue(mapper.writeValueAsString(full), RunUsage.class);
        assertEquals(full, restored);

        RunUsage withExtra =
                mapper.readValue(
                        "{\"input_tokens\":10,\"output_tokens\":5,\"total_tokens\":15,\"complete\":true,\"legacy\":99}",
                        RunUsage.class);
        assertEquals(10L, withExtra.inputTokens());
        assertEquals(5L, withExtra.outputTokens());
        assertEquals(15L, withExtra.totalTokens());
        assertEquals(Boolean.TRUE, withExtra.complete());
    }
}
