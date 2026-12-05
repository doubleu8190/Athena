package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.JacksonConfig;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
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
                runMapper, runEventMapper, redisTemplate, JacksonConfig.sharedJsonMapper(), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void publish_insertsEventAndSendsToRedisOrDefersUntilAfterCommit() {
        when(runMapper.incrementAndGetEventSequence("run_1", NOW)).thenReturn(5L);

        RunEventEntity evt = publisher.publish("run_1", "sess_1", "run_completed", Map.of("ok", true));
        assertThat(evt.getSequence()).isEqualTo(5L);
        assertThat(evt.getType()).isEqualTo("run_completed");
        verify(runEventMapper).insert(evt);
        verify(redisTemplate).convertAndSend(eq(RunEventPublisher.channelForRun("run_1")), any(String.class));

        // Inside active transaction -> defers publish until afterCommit
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        RunEventEntity txEvt = publisher.publish("run_1", "sess_1", "step_done", null);
        assertThat(txEvt.getPayload()).isEmpty();
        verify(redisTemplate, org.mockito.Mockito.times(1)).convertAndSend(any(), any(String.class));

        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCommit();
        }
        verify(redisTemplate, org.mockito.Mockito.times(2)).convertAndSend(any(), any(String.class));
    }

    @Test
    void publishAndEphemeral_handleNullRedisAndRedisFailuresGracefully() {
        RunEventPublisher noRedis = new RunEventPublisher(
                runMapper, runEventMapper, (StringRedisTemplate) null, JacksonConfig.sharedJsonMapper(), Clock.fixed(NOW, ZoneOffset.UTC));
        when(runMapper.incrementAndGetEventSequence("run_2", NOW)).thenReturn(null);
        RunEventEntity evt = noRedis.publish("run_2", "sess_1", "started", Map.of());
        assertThat(evt.getSequence()).isEqualTo(1L);
        noRedis.publishEphemeral("run_2", "text_delta", Map.of("delta", "hi"));

        // With Redis throwing exception -> swallowed without breaking flow
        doThrow(new RuntimeException("redis down")).when(redisTemplate).convertAndSend(any(), any(String.class));
        publisher.publish("run_1", "sess_1", "err_test", Map.of());
        publisher.publishEphemeral("run_1", "text_delta", Map.of("delta", "hi"));
    }
}
