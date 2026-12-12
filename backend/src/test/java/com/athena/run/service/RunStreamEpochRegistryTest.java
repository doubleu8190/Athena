package com.athena.run.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

class RunStreamEpochRegistryTest {

    private static final Instant NOW = Instant.parse("2026-12-08T00:00:00Z");

    private RunMapper runMapper;
    private StringRedisTemplate redisTemplate;
    private RunStreamEpochRegistry registry;

    @BeforeEach
    void setUp() {
        runMapper = mock(RunMapper.class);
        redisTemplate = mock(StringRedisTemplate.class);
        registry = new RunStreamEpochRegistry(
                runMapper, redisTemplate, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void registersOnlyTheCurrentRunningOwnerWithAnUnexpiredLease() {
        RunEntity current = new RunEntity();
        current.setId("run_1");
        current.setWorkerId("worker_1");
        current.setExecutionEpoch(9L);
        current.setStatus(RunStatus.RUNNING);
        current.setLeaseExpiresAt(NOW.plusSeconds(5));
        when(runMapper.selectByIdForUpdate("run_1")).thenReturn(current);
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any(), any()))
                .thenReturn(1L);

        assertTrue(registry.register("run_1", "worker_1", 9L));
        verify(redisTemplate)
                .execute(
                        any(RedisScript.class),
                        eq(
                                List.of(
                                        RunStreamProtocol.epochKey("run_1"),
                                        RunStreamProtocol.metaKey("run_1"),
                                        RunStreamProtocol.streamKey("run_1"))),
                        eq("9"),
                        eq(Long.toString(RunStreamEpochRegistry.KEY_RETENTION.toMillis())),
                        any(String.class),
                        eq("run_1"),
                        eq(Long.toString(RunStreamEpochRegistry.DEFAULT_MAX_PAYLOAD_BYTES)));
    }

    @Test
    void refusesStaleOwnerExpiredLeaseAndMissingRedisWithoutRegistering() {
        RunEntity current = new RunEntity();
        current.setId("run_1");
        current.setWorkerId("worker_2");
        current.setExecutionEpoch(10L);
        current.setStatus(RunStatus.RUNNING);
        current.setLeaseExpiresAt(NOW.plusSeconds(5));
        when(runMapper.selectByIdForUpdate("run_1")).thenReturn(current);

        assertFalse(registry.register("run_1", "worker_1", 9L));
        current.setWorkerId("worker_1");
        current.setLeaseExpiresAt(NOW);
        assertFalse(registry.register("run_1", "worker_1", 10L));
        verify(redisTemplate, org.mockito.Mockito.never())
                .execute(any(RedisScript.class), anyList(), any(), any(), any(), any(), any());

        RunStreamEpochRegistry noRedis =
                new RunStreamEpochRegistry(
                        runMapper, (StringRedisTemplate) null, Clock.fixed(NOW, ZoneOffset.UTC));
        assertFalse(noRedis.register("run_1", "worker_1", 10L));
    }
}
