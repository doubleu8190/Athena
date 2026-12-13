package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.JacksonConfig;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.run.service.RunContextSnapshotStore.RunContextSnapshot;
import java.net.URI;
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
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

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
    void skipsReadAndWriteWhenDisabled() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RunContextSnapshotStore store =
                new RunContextSnapshotStore(redis, clock, false, Duration.ofHours(24), 1024 * 1024);

        store.save(sampleSnapshot("run_1", 1L, 10L));
        assertThat(store.load("run_1")).isEmpty();

        verify(redis, never()).execute(any(RedisScript.class), anyList(), any());
        verify(redis, never()).opsForHash();
    }

    @Test
    @SuppressWarnings("unchecked")
    void savesAndLoadsSnapshotWithTextMultimodalPartsAndToolCalls() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashOps);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any())).thenReturn(1L);

        RunContextSnapshotStore store =
                new RunContextSnapshotStore(redis, clock, true, Duration.ofHours(12), 1024 * 1024);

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
                                                Map.of("url", "https://example.com/a.png")))),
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
                                                Map.of("name", "ping", "arguments", "{}")))),
                        ChatMessage.ofToolResult("call_1", "pong"));
        RunContextSnapshot snapshot =
                new RunContextSnapshot(
                        RunContextSnapshotStore.SCHEMA_VERSION,
                        "run_1",
                        2L,
                        5L,
                        12L,
                        2,
                        messages,
                        clock.instant());

        store.save(snapshot);

        ArgumentCaptor<Object> jsonCaptor = ArgumentCaptor.forClass(Object.class);
        verify(redis)
                .execute(
                        any(RedisScript.class),
                        eq(List.of(RunContextSnapshotStore.snapshotKey("run_1"))),
                        eq("2"),
                        jsonCaptor.capture(),
                        eq(String.valueOf(Duration.ofHours(12).toMillis())));
        String storedJson = (String) jsonCaptor.getValue();
        when(hashOps.get(RunContextSnapshotStore.snapshotKey("run_1"), RunContextSnapshotStore.FIELD_PAYLOAD))
                .thenReturn(storedJson);

        Optional<RunContextSnapshot> loaded = store.load("run_1");
        assertThat(loaded).isPresent();
        RunContextSnapshot restored = loaded.get();
        assertThat(restored.runId()).isEqualTo("run_1");
        assertThat(restored.executionEpoch()).isEqualTo(2L);
        assertThat(restored.contextCutoffSequence()).isEqualTo(5L);
        assertThat(restored.lastExecutionSequence()).isEqualTo(12L);
        assertThat(restored.executionPrefixEndIndex()).isEqualTo(2);
        assertThat(restored.messages()).hasSize(4);
        assertThat(restored.messages().get(1).content()).isInstanceOf(List.class);
        assertThat(restored.messages().get(2).toolCalls()).hasSize(1);
        assertThat(restored.messages().get(3).toolCallId()).isEqualTo("call_1");
        assertThat(restored.messages().get(3).content()).isEqualTo("pong");
    }

    @Test
    @SuppressWarnings("unchecked")
    void returnsEmptyAndDoesNotThrowWhenRedisFails() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashOps);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any()))
                .thenThrow(new RuntimeException("redis down"));
        when(hashOps.get(any(), any())).thenThrow(new RuntimeException("redis down"));

        RunContextSnapshotStore store =
                new RunContextSnapshotStore(redis, clock, true, Duration.ofHours(24), 1024 * 1024);

        store.save(sampleSnapshot("run_err", 1L, 5L));
        assertThat(store.load("run_err")).isEmpty();
        store.delete("run_err");
    }

    @Test
    @SuppressWarnings("unchecked")
    void ignoresUnknownFieldsOnDeserialization() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashOps);
        String json =
                JacksonConfig.sharedJsonMapper()
                        .writeValueAsString(
                                Map.of(
                                        "schema_version", 1,
                                        "run_id", "run_compat",
                                        "execution_epoch", 1,
                                        "last_execution_sequence", 4,
                                        "execution_prefix_end_index", 1,
                                        "extra_future_field", "ignored",
                                        "messages", List.of(Map.of("role", "user", "content", "hi"))));
        when(hashOps.get(RunContextSnapshotStore.snapshotKey("run_compat"), RunContextSnapshotStore.FIELD_PAYLOAD))
                .thenReturn(json);

        RunContextSnapshotStore store =
                new RunContextSnapshotStore(redis, clock, true, Duration.ofHours(24), 1024 * 1024);

        Optional<RunContextSnapshot> loaded = store.load("run_compat");
        assertThat(loaded).isPresent();
        assertThat(loaded.get().messages()).hasSize(1);
        assertThat(loaded.get().messages().get(0).content()).isEqualTo("hi");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "ATHENA_EPOCH_TEST_REDIS_URL", matches = ".+")
    void guardsSnapshotWritesAndOversizeCleanupInRedis() {
        URI redisUri = URI.create(System.getenv("ATHENA_EPOCH_TEST_REDIS_URL"));
        var configuration = new RedisStandaloneConfiguration(redisUri.getHost(), redisUri.getPort());
        var factory = new LettuceConnectionFactory(configuration);
        factory.afterPropertiesSet();
        factory.start();

        var redis = new StringRedisTemplate(factory);
        var store = new RunContextSnapshotStore(redis, clock, true, Duration.ofMinutes(2), 1024);
        String runId = "ctx_test_" + UUID.randomUUID();
        String key = RunContextSnapshotStore.snapshotKey(runId);
        long oldEpoch = 9_007_199_254_740_992L;
        long newEpoch = oldEpoch + 1L;
        try {
            store.save(sampleSnapshot(runId, oldEpoch, 5L));
            store.save(sampleSnapshot(runId, newEpoch, 10L));
            store.save(sampleSnapshot(runId, oldEpoch, 20L));
            assertThat(store.load(runId)).contains(sampleSnapshot(runId, newEpoch, 10L));

            redis.expire(key, Duration.ofSeconds(30));
            store.save(sampleSnapshot(runId, newEpoch, 30L));
            assertThat(store.load(runId)).contains(sampleSnapshot(runId, newEpoch, 30L));
            assertThat(redis.getExpire(key, TimeUnit.SECONDS)).isBetween(110L, 120L);

            store.save(oversizedSnapshot(runId, oldEpoch));
            assertThat(store.load(runId)).contains(sampleSnapshot(runId, newEpoch, 30L));
            store.save(oversizedSnapshot(runId, newEpoch));
            assertThat(store.load(runId)).isEmpty();

            store.save(sampleSnapshot(runId, newEpoch, 40L));
            store.delete(runId);
            assertThat(redis.hasKey(key)).isFalse();
        } finally {
            try {
                redis.delete(key);
            } finally {
                factory.destroy();
            }
        }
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
