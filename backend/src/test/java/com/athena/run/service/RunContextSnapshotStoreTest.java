package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.JacksonConfig;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.service.RunContextSnapshotStore.RunContextSnapshot;
import com.athena.run.worker.compression.CompressionModels.EpisodeFact;
import com.athena.run.worker.compression.CompressionModels.EpisodePayload;
import com.athena.run.worker.compression.CompressionModels.LedgerItem;
import com.athena.run.worker.compression.CompressionModels.MidRunCompressionState;
import com.athena.run.worker.compression.CompressionModels.MidRunEpisode;
import com.athena.run.worker.compression.CompressionModels.WorkingStateLedger;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class RunContextSnapshotStoreTest {

    private final Clock clock =
            Clock.fixed(Instant.parse("2026-12-12T15:00:00Z"), ZoneOffset.UTC);

    @Test
    void degradesGracefullyWhenRedisIsNull() {
        RunContextSnapshotStore store =
                new RunContextSnapshotStore(null, clock, true, Duration.ofHours(24), 1024 * 1024);

        store.save(sampleSnapshot("run_1", 1L, 10L));
        assertThat(store.load("run_1")).isEmpty();
        store.delete("run_1");
    }

    @Test
    void skipsReadAndWriteWhenDisabled() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_ctx_disabled",
                ctx -> {
                    String runId = "ctx_dis_" + UUID.randomUUID();
                    ctx.trackRunRedisKeys(runId);
                    RunContextSnapshotStore store =
                            new RunContextSnapshotStore(
                                    ctx.redis(), clock, false, Duration.ofHours(24), 1024 * 1024);

                    store.save(sampleSnapshot(runId, 1L, 10L));
                    assertThat(store.load(runId)).isEmpty();
                    assertThat(ctx.redis().hasKey(RunContextSnapshotStore.snapshotKey(runId)))
                            .isFalse();
                });
    }

    @Test
    void savesAndLoadsSnapshotWithTextMultimodalPartsAndToolCalls() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_ctx_roundtrip",
                ctx -> {
                    String runId = "ctx_rt_" + UUID.randomUUID();
                    ctx.trackRunRedisKeys(runId);
                    RunContextSnapshotStore store =
                            new RunContextSnapshotStore(
                                    ctx.redis(), clock, true, Duration.ofHours(12), 1024 * 1024);

                    List<ChatMessage> messages =
                            List.of(
                                    ChatMessage.ofText("system", "sys"),
                                    ChatMessage.ofParts(
                                            "user",
                                            List.of(
                                                    Map.of("type", "text", "text", "hello"),
                                                    Map.of(
                                                            "type",
                                                            "image_url",
                                                            "image_url",
                                                            Map.of(
                                                                    "url",
                                                                    "https://example.com/a.png")))),
                                    new ChatMessage(
                                            "assistant",
                                            "",
                                            null,
                                            List.of(
                                                    Map.of(
                                                            "id",
                                                            "call_1",
                                                            "type",
                                                            "function",
                                                            "function",
                                                            Map.of(
                                                                    "name",
                                                                    "ping",
                                                                    "arguments",
                                                                    "{}")))),
                                    ChatMessage.ofToolResult("call_1", "pong"));
                    RunContextSnapshot snapshot =
                            new RunContextSnapshot(
                                    RunContextSnapshotStore.SCHEMA_VERSION,
                                    runId,
                                    2L,
                                    5L,
                                    12L,
                                    2,
                                    messages,
                                    clock.instant());

                    store.save(snapshot);

                    Optional<RunContextSnapshot> loaded = store.load(runId);
                    assertThat(loaded).isPresent();
                    RunContextSnapshot restored = loaded.get();
                    assertThat(restored.runId()).isEqualTo(runId);
                    assertThat(restored.executionEpoch()).isEqualTo(2L);
                    assertThat(restored.contextCutoffSequence()).isEqualTo(5L);
                    assertThat(restored.lastExecutionSequence()).isEqualTo(12L);
                    assertThat(restored.executionPrefixEndIndex()).isEqualTo(2);
                    assertThat(restored.messages()).hasSize(4);
                    assertThat(restored.messages().get(1).content()).isInstanceOf(List.class);
                    assertThat(restored.messages().get(2).toolCalls()).hasSize(1);
                    assertThat(restored.messages().get(3).toolCallId()).isEqualTo("call_1");
                    assertThat(restored.messages().get(3).content()).isEqualTo("pong");
                });
    }

    @Test
    void ignoresUnknownFieldsOnDeserialization() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_ctx_compat",
                ctx -> {
                    String runId = "ctx_compat_" + UUID.randomUUID();
                    ctx.trackRunRedisKeys(runId);
                    String key = RunContextSnapshotStore.snapshotKey(runId);
                    String json =
                            JacksonConfig.sharedJsonMapper()
                                    .writeValueAsString(
                                            Map.of(
                                                    "schema_version",
                                                    RunContextSnapshotStore.SCHEMA_VERSION,
                                                    "run_id",
                                                    runId,
                                                    "execution_epoch",
                                                    1,
                                                    "last_execution_sequence",
                                                    4,
                                                    "execution_prefix_end_index",
                                                    1,
                                                    "extra_future_field",
                                                    "ignored",
                                                    "messages",
                                                    List.of(
                                                            Map.of(
                                                                    "role",
                                                                    "user",
                                                                    "content",
                                                                    "hi"))));
                    ctx.redis()
                            .opsForHash()
                            .put(key, RunContextSnapshotStore.FIELD_PAYLOAD, json);

                    RunContextSnapshotStore store =
                            new RunContextSnapshotStore(
                                    ctx.redis(), clock, true, Duration.ofHours(24), 1024 * 1024);

                    Optional<RunContextSnapshot> loaded = store.load(runId);
                    assertThat(loaded).isPresent();
                    assertThat(loaded.get().messages()).hasSize(1);
                    assertThat(loaded.get().messages().get(0).content()).isEqualTo("hi");
                });
    }

    @Test
    void guardsSnapshotWritesAndOversizeCleanupInRedis() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_ctx_guard",
                ctx -> {
                    RunContextSnapshotStore store =
                            new RunContextSnapshotStore(
                                    ctx.redis(), clock, true, Duration.ofMinutes(2), 1024);
                    String runId = "ctx_test_" + UUID.randomUUID();
                    ctx.trackRunRedisKeys(runId);
                    String key = RunContextSnapshotStore.snapshotKey(runId);
                    long oldEpoch = 9_007_199_254_740_992L;
                    long newEpoch = oldEpoch + 1L;

                    store.save(sampleSnapshot(runId, oldEpoch, 5L));
                    store.save(sampleSnapshot(runId, newEpoch, 10L));
                    store.save(sampleSnapshot(runId, oldEpoch, 20L));
                    assertThat(store.load(runId)).contains(sampleSnapshot(runId, newEpoch, 10L));

                    ctx.redis().expire(key, Duration.ofSeconds(30));
                    store.save(sampleSnapshot(runId, newEpoch, 30L));
                    assertThat(store.load(runId)).contains(sampleSnapshot(runId, newEpoch, 30L));
                    assertThat(ctx.redis().getExpire(key, TimeUnit.SECONDS))
                            .isBetween(110L, 120L);

                    store.save(oversizedSnapshot(runId, oldEpoch));
                    assertThat(store.load(runId)).contains(sampleSnapshot(runId, newEpoch, 30L));
                    store.save(oversizedSnapshot(runId, newEpoch));
                    assertThat(store.load(runId)).isEmpty();

                    store.save(sampleSnapshot(runId, newEpoch, 40L));
                    store.delete(runId);
                    assertThat(ctx.redis().hasKey(key)).isFalse();
                });
    }

    @Test
    void savesAndLoadsV2MidRunCompressionStateAndPreservesSchemaVersionCheck() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_ctx_v2",
                ctx -> {
                    String runId = "ctx_v2_" + UUID.randomUUID();
                    ctx.trackRunRedisKeys(runId);
                    RunContextSnapshotStore store =
                            new RunContextSnapshotStore(
                                    ctx.redis(), clock, true, Duration.ofHours(1), 1024 * 1024);

                    WorkingStateLedger ledger = new WorkingStateLedger(
                            4L,
                            List.of(new LedgerItem(
                                    "decision", "D1", "CAND-001", "进入终面", "active",
                                    null, "tool_call_id:tc_1", List.of("CAND-001"))),
                            List.of());
                    MidRunEpisode ep = new MidRunEpisode(
                            0, 1, 3,
                            new EpisodePayload(
                                    "已完成初筛",
                                    List.of(new EpisodeFact("候选人通过", "CAND-001", null, "tool_call_id:tc_1", List.of("CAND-001"))),
                                    List.of(),
                                    List.of("tool_call_id:tc_1")),
                            "verified");
                    MidRunCompressionState midState = new MidRunCompressionState(3, ledger, List.of(ep));

                    RunContextSnapshot snap = new RunContextSnapshot(
                            RunContextSnapshotStore.SCHEMA_VERSION,
                            runId, 2L, 10L, 15L, 2,
                            List.of(ChatMessage.ofText("system", "sys")),
                            clock.instant(),
                            midState);
                    store.save(snap);

                    RunContextSnapshot loaded = store.load(runId).orElseThrow();
                    assertThat(loaded.schemaVersion()).isEqualTo(2);
                    assertThat(loaded.midRunState()).isNotNull();
                    assertThat(loaded.midRunState().compactedThroughRound()).isEqualTo(3);
                    assertThat(loaded.midRunState().ledger().items()).hasSize(1);
                    assertThat(loaded.midRunState().activeEpisodes()).hasSize(1);

                    // 验证历史 v1 schema 快照版本号为 1（将在 RunContextAssembler 校验中被识别为失效回退全量构建）
                    String legacyRunId = "ctx_v1_" + UUID.randomUUID();
                    ctx.trackRunRedisKeys(legacyRunId);
                    String v1Json = JacksonConfig.sharedJsonMapper().writeValueAsString(Map.of(
                            "schema_version", 1,
                            "run_id", legacyRunId,
                            "execution_epoch", 1,
                            "last_execution_sequence", 5,
                            "execution_prefix_end_index", 1,
                            "messages", List.of(Map.of("role", "user", "content", "legacy"))));
                    ctx.redis().opsForHash().put(
                            RunContextSnapshotStore.snapshotKey(legacyRunId),
                            RunContextSnapshotStore.FIELD_PAYLOAD,
                            v1Json);
                    RunContextSnapshot v1Loaded = store.load(legacyRunId).orElseThrow();
                    assertThat(v1Loaded.schemaVersion()).isEqualTo(1);
                    assertThat(v1Loaded.schemaVersion()).isNotEqualTo(RunContextSnapshotStore.SCHEMA_VERSION);
                });
    }

    private RunContextSnapshot oversizedSnapshot(String runId, long epoch) {
        return new RunContextSnapshot(
                RunContextSnapshotStore.SCHEMA_VERSION,
                runId,
                epoch,
                1L,
                50L,
                1,
                List.of(ChatMessage.ofText("user", "长".repeat(500))),
                clock.instant());
    }

    private RunContextSnapshot sampleSnapshot(String runId, long epoch, long lastExecSeq) {
        return new RunContextSnapshot(
                RunContextSnapshotStore.SCHEMA_VERSION,
                runId,
                epoch,
                1L,
                lastExecSeq,
                1,
                List.of(ChatMessage.ofText("user", "hello")),
                clock.instant());
    }
}
