package com.athena.run.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.run.service.RunMidCompactionCheckpointStore.MidCompactionCheckpoint;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class RunMidCompactionCheckpointStoreTest {

    private final Clock clock = Clock.fixed(Instant.parse("2026-12-11T10:00:00Z"), ZoneOffset.UTC);

    @Test
    void degradesGracefullyWhenRedisIsNull() {
        RunMidCompactionCheckpointStore store = new RunMidCompactionCheckpointStore((StringRedisTemplate) null, clock);
        store.saveIfNewer(new MidCompactionCheckpoint("run_1", 1L, 5L, "summary", "cmpol_1", null));
        assertTrue(store.load("run_1").isEmpty());
        store.delete("run_1");
    }

    @Test
    @SuppressWarnings("unchecked")
    void savesLoadsAndEnforcesMonotonicSequenceGuard() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);

        RunMidCompactionCheckpointStore store = new RunMidCompactionCheckpointStore(redis, clock);
        String key = RunMidCompactionCheckpointStore.checkpointKey("run_1");

        when(valueOps.get(key)).thenReturn(null);
        store.saveIfNewer(new MidCompactionCheckpoint("run_1", 2L, 8L, "sum_v1", "cmpol_1", clock.instant()));
        verify(valueOps).set(eq(key), any(String.class), eq(Duration.ofHours(24)));

        String storedJson =
                "{\"run_id\":\"run_1\",\"execution_epoch\":2,\"covered_through_exec_seq\":8,\"summary_text\":\"sum_v1\",\"policy_version_id\":\"cmpol_1\",\"created_at\":\"2026-12-11T10:00:00Z\"}";
        when(valueOps.get(key)).thenReturn(storedJson);

        Optional<MidCompactionCheckpoint> loaded = store.load("run_1");
        assertTrue(loaded.isPresent());
        assertEquals(8L, loaded.get().coveredThroughExecSeq());
        assertEquals("sum_v1", loaded.get().summaryText());

        // 同 epoch 但 sequence 未推进，不应覆盖写入
        store.saveIfNewer(new MidCompactionCheckpoint("run_1", 2L, 8L, "sum_old", "cmpol_1", clock.instant()));
        verify(valueOps, never()).set(eq(key), eq("sum_old"), any(Duration.class));

        // 终态删除
        store.delete("run_1");
        verify(redis).delete(key);
    }

    @Test
    @SuppressWarnings("unchecked")
    void swallowsRedisExceptionsWithoutFailingRun() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(any())).thenThrow(new RuntimeException("redis down"));

        RunMidCompactionCheckpointStore store = new RunMidCompactionCheckpointStore(redis, clock);
        assertTrue(store.load("run_1").isEmpty());
    }
}
