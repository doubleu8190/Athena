package com.athena.run.service;


import com.athena.config.TestProperties;
import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.properties.RunStreamProperties;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.security.enums.UserRole;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;

class RunEventPublisherTest {

    @Test
    void publish_persistsEventsInDatabaseWithoutAppendingLegacyStreamEntries() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_evt_pub",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    String runId = "run_pub_" + UUID.randomUUID();
                    ctx.trackRunRedisKeys(runId);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "sess_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            runId,
                            "sess_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            now);

                    RunEventEntity evt =
                            ctx.eventPublisher()
                                    .publish(
                                            runId,
                                            "sess_1",
                                            RunEventType.RUN_COMPLETED,
                                            Map.of("ok", true));
                    assertThat(evt.getSequence()).isEqualTo(1L);
                    assertThat(evt.getType()).isEqualTo(RunEventType.RUN_COMPLETED);
                    assertThat(ctx.runEventMapper().listAfterSequence(runId, "sess_1", 0L, 10))
                            .hasSize(1);
                    List<MapRecord<String, Object, Object>> entries1 =
                            ctx.redis()
                                    .opsForStream()
                                    .range(RunStreamProtocol.streamKey(runId), Range.unbounded());
                    assertThat(entries1).isEmpty();

                    // 活跃事务内发布：提交前 Redis Stream 不增加，提交后追加
                    ctx.transactionTemplate()
                            .executeWithoutResult(
                                    status -> {
                                        RunEventEntity txEvt =
                                                ctx.eventPublisher()
                                                        .publish(
                                                                runId,
                                                                "sess_1",
                                                                RunEventType.RUN_STARTED,
                                                                null);
                                        assertThat(txEvt.getSequence()).isEqualTo(2L);
                                        assertThat(txEvt.getPayload()).isEmpty();
                                        List<MapRecord<String, Object, Object>> midEntries =
                                                ctx.redis()
                                                        .opsForStream()
                                                        .range(
                                                                RunStreamProtocol.streamKey(runId),
                                                                Range.unbounded());
                                        assertThat(midEntries).isEmpty();
                                    });

                    List<MapRecord<String, Object, Object>> entries2 =
                            ctx.redis()
                                    .opsForStream()
                                    .range(RunStreamProtocol.streamKey(runId), Range.unbounded());
                    assertThat(entries2).isEmpty();
                    assertThat(ctx.runEventMapper().listAfterSequence(runId, "sess_1", 0L, 10))
                            .extracting(RunEventEntity::getSequence)
                            .containsExactly(1L, 2L);
                });
    }

    @Test
    void publishAndEphemeral_handleNullRedisAndStatusTransitions() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_evt_eph",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    String runNoRedis = "run_noredis_" + UUID.randomUUID();
                    String runCap = "run_cap_" + UUID.randomUUID();
                    ctx.trackRunRedisKeys(runCap);

                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "sess_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "sess_2", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            runNoRedis,
                            "sess_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            runCap,
                            "sess_2",
                            "usr_1",
                            RunStatus.RUNNING,
                            0,
                            null,
                            "worker_1",
                            3L,
                            now.plusSeconds(60),
                            now);

                    RunEventPublisher noRedis =
                            new RunEventPublisher(
                                    ctx.runMapper(),
                                    ctx.runEventMapper(),
                                    (StringRedisTemplate) null,
                                    ctx.clock());
                    RunEventEntity evt =
                            noRedis.publish(
                                    runNoRedis, "sess_1", RunEventType.RUN_STARTED, Map.of());
                    assertThat(evt.getSequence()).isEqualTo(1L);
                    assertThat(noRedis.publishEphemeral(runNoRedis, 1L, 1, 1L, "text_delta", "hi"))
                            .isFalse();

                    RunStreamProperties smallCap =
                            TestProperties.runStream()
                                    .maxPayloadBytesPerRun(1024L)
                                    .build();
                    RunEventPublisher capped =
                            new RunEventPublisher(
                                    ctx.runMapper(),
                                    ctx.runEventMapper(),
                                    ctx.redis(),
                                    ctx.clock(),
                                    smallCap);

                    // 未注册 epoch 前被拒绝
                    assertThat(capped.publishEphemeral(runCap, 3L, 2, 1L, "text_delta", "hi"))
                            .isFalse();

                    assertThat(ctx.epochRegistry().register(runCap, "worker_1", 3L)).isTrue();
                    // OK
                    assertThat(capped.publishEphemeral(runCap, 3L, 2, 1L, "text_delta", "hi"))
                            .isTrue();
                    // DUP（同序号幂等重试）
                    assertThat(capped.publishEphemeral(runCap, 3L, 2, 1L, "text_delta", "hi"))
                            .isTrue();
                    // 旧代次被拒绝
                    assertThat(capped.publishEphemeral(runCap, 2L, 2, 2L, "text_delta", "old"))
                            .isFalse();
                    // 超出容量上限返回 false 并标记 incomplete
                    assertThat(
                                    capped.publishEphemeral(
                                            runCap, 3L, 2, 2L, "text_delta", "x".repeat(1024)))
                            .isFalse();
                    assertThat(
                                    ctx.redis()
                                            .opsForHash()
                                            .get(RunStreamProtocol.metaKey(runCap), "completeness"))
                            .isEqualTo("incomplete");
                });
    }

    @Test
    void suppressRealtimeForCurrentThread_persistsToDbWithoutBroadcastingToRedis()
            throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_evt_suppress",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    String runId = "run_eval_" + UUID.randomUUID();
                    ctx.trackRunRedisKeys(runId);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "sess_eval", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            runId,
                            "sess_eval",
                            "usr_1",
                            RunStatus.RUNNING,
                            now);

                    try (AutoCloseable ignored =
                            RunEventPublisher.suppressRealtimeForCurrentThread()) {
                        assertThat(RunEventPublisher.isRealtimeSuppressed()).isTrue();
                        RunEventEntity evt =
                                ctx.eventPublisher()
                                        .publish(
                                                runId,
                                                "sess_eval",
                                                RunEventType.RUN_COMPLETED,
                                                Map.of("ok", true));
                        assertThat(evt.getSequence()).isEqualTo(1L);
                        assertThat(
                                        ctx.runEventMapper()
                                                .listAfterSequence(runId, "sess_eval", 0L, 10))
                                .hasSize(1);
                        assertThat(
                                        ctx.eventPublisher()
                                                .publishEphemeral(
                                                        runId, 1L, 1, 1L, "text_delta", "hi"))
                                .isFalse();
                        ctx.eventPublisher().applyTerminalRetention(runId);
                        assertThat(ctx.redis().hasKey(RunStreamProtocol.streamKey(runId)))
                                .isFalse();
                    }
                    assertThat(RunEventPublisher.isRealtimeSuppressed()).isFalse();
                });
    }
}
