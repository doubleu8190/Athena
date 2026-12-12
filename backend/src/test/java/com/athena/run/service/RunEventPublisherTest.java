package com.athena.run.service;

import com.athena.run.enums.RunEventType;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.JacksonConfig;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class RunEventPublisherTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private RunMapper runMapper;
    private RunEventMapper runEventMapper;
    private StringRedisTemplate redisTemplate;
    private RunEventPublisher publisher;

    @BeforeEach
    void setUp() {
        runMapper = mock(RunMapper.class);
        runEventMapper = mock(RunEventMapper.class);
        redisTemplate = mock(StringRedisTemplate.class);
        publisher = new RunEventPublisher(
                runMapper,
                runEventMapper,
                redisTemplate,
                JacksonConfig.sharedJsonMapper(),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void publish_insertsEventAndAppendsToStreamOrDefersUntilAfterCommit() {
        when(runMapper.incrementAndGetEventSequence("run_1", NOW)).thenReturn(5L);

        RunEventEntity evt = publisher.publish("run_1", "sess_1", RunEventType.RUN_COMPLETED, Map.of("ok", true));
        assertThat(evt.getSequence()).isEqualTo(5L);
        assertThat(evt.getType()).isEqualTo(RunEventType.RUN_COMPLETED);
        verify(runEventMapper).insert(evt);
        verify(redisTemplate, times(1))
                .execute(
                        any(RedisScript.class),
                        eq(List.of(RunStreamProtocol.streamKey("run_1"))),
                        eq("run_1"),
                        eq("5"));

        // Inside active transaction -> defers publish until afterCommit
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        RunEventEntity txEvt = publisher.publish("run_1", "sess_1", RunEventType.RUN_STARTED, null);
        assertThat(txEvt.getPayload()).isEmpty();
        verify(redisTemplate, times(1))
                .execute(any(RedisScript.class), anyList(), any(), any());

        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCommit();
        }
        verify(redisTemplate, times(2))
                .execute(any(RedisScript.class), anyList(), any(), any());
    }

    @Test
    void publishAndEphemeral_handleNullRedisAndRetriesGracefully() {
        RunEventPublisher noRedis = new RunEventPublisher(
                runMapper,
                runEventMapper,
                (StringRedisTemplate) null,
                JacksonConfig.sharedJsonMapper(),
                Clock.fixed(NOW, ZoneOffset.UTC));
        when(runMapper.incrementAndGetEventSequence("run_2", NOW)).thenReturn(null);
        RunEventEntity evt = noRedis.publish("run_2", "sess_1", RunEventType.RUN_STARTED, Map.of());
        assertThat(evt.getSequence()).isEqualTo(1L);
        assertThat(noRedis.publishEphemeral("run_2", 1L, 1, 1L, "text_delta", "hi")).isFalse();

        // First attempt throws, second idempotent retry succeeds
        when(redisTemplate.execute(
                        any(RedisScript.class),
                        eq(List.of(
                                RunStreamProtocol.epochKey("run_1"),
                                RunStreamProtocol.metaKey("run_1"),
                                RunStreamProtocol.streamKey("run_1"))),
                        any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("timeout"))
                .thenReturn("DUP|100-1");
        assertThat(publisher.publishEphemeral("run_1", 1L, 1, 1L, "text_delta", "hi")).isTrue();

        // Both attempts throw -> marks incomplete and returns false
        doThrow(new RuntimeException("redis down"))
                .when(redisTemplate)
                .execute(
                        any(RedisScript.class),
                        eq(List.of(
                                RunStreamProtocol.epochKey("run_1"),
                                RunStreamProtocol.metaKey("run_1"),
                                RunStreamProtocol.streamKey("run_1"))),
                        any(), any(), any(), any(), any(), any(), any(), any());
        assertThat(publisher.publishEphemeral("run_1", 1L, 1, 2L, "text_delta", "hi")).isFalse();
        verify(redisTemplate)
                .execute(
                        any(RedisScript.class),
                        eq(List.of(RunStreamProtocol.epochKey("run_1"), RunStreamProtocol.metaKey("run_1"))),
                        eq("1"),
                        eq("write_failed"));
    }

    @Test
    void publishEphemeral_handlesOkDupAndRejectionStatuses() {
        when(redisTemplate.execute(
                        any(RedisScript.class),
                        eq(List.of(
                                RunStreamProtocol.epochKey("run_1"),
                                RunStreamProtocol.metaKey("run_1"),
                                RunStreamProtocol.streamKey("run_1"))),
                        eq("3"),
                        eq("1"),
                        eq("2"),
                        eq("text_delta"),
                        eq("hi"),
                        any(String.class),
                        any(String.class),
                        eq("run_1")))
                .thenReturn("OK|100-0", "DUP|100-0", "REJECTED", "CAPACITY", null);

        assertThat(publisher.publishEphemeral("run_1", 3L, 2, 1L, "text_delta", "hi")).isTrue();
        assertThat(publisher.publishEphemeral("run_1", 3L, 2, 1L, "text_delta", "hi")).isTrue();
        assertThat(publisher.publishEphemeral("run_1", 3L, 2, 1L, "text_delta", "hi")).isFalse();
        assertThat(publisher.publishEphemeral("run_1", 3L, 2, 1L, "text_delta", "hi")).isFalse();
        assertThat(publisher.publishEphemeral("run_1", 3L, 2, 1L, "text_delta", "hi")).isFalse();
    }

    @Test
    void suppressRealtimeForCurrentThread_persistsToDbWithoutBroadcastingToRedis() throws Exception {
        when(runMapper.incrementAndGetEventSequence("run_eval", NOW)).thenReturn(1L);

        try (AutoCloseable ignored = RunEventPublisher.suppressRealtimeForCurrentThread()) {
            assertThat(RunEventPublisher.isRealtimeSuppressed()).isTrue();
            RunEventEntity evt =
                    publisher.publish("run_eval", "sess_eval", RunEventType.RUN_COMPLETED, Map.of("ok", true));
            assertThat(evt.getSequence()).isEqualTo(1L);
            verify(runEventMapper).insert(evt);
            assertThat(publisher.publishEphemeral("run_eval", 1L, 1, 1L, "text_delta", "hi"))
                    .isFalse();
            publisher.applyTerminalRetention("run_eval");
            verify(redisTemplate, never()).execute(any(RedisScript.class), anyList(), any(), any());
        }
        assertThat(RunEventPublisher.isRealtimeSuppressed()).isFalse();
    }
}
