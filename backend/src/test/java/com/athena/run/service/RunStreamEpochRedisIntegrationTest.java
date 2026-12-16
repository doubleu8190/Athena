package com.athena.run.service;


import com.athena.config.TestProperties;
import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.properties.RunStreamProperties;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.RunIntegrationTestSupport.RunContext;
import com.athena.run.enums.RunStatus;
import com.athena.security.enums.UserRole;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;

/**
 * 隔离 PostgreSQL 与真实 Redis Streams Lua 脚本端到端验证（0 Mock / 0 Proxy）。
 */
class RunStreamEpochRedisIntegrationTest {

    private static String seedRunningRun(RunContext ctx, long epoch) {
        Instant now = ctx.clock().instant();
        RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_ep", UserRole.MEMBER, now);
        RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_ep", "usr_ep", null, now);
        String id = "epoch_validation_" + UUID.randomUUID();
        ctx.trackRunRedisKeys(id);
        RunIntegrationTestSupport.seedRun(
                ctx.transactionTemplate(),
                ctx.jdbc(),
                id,
                "ses_ep",
                "usr_ep",
                RunStatus.RUNNING,
                0,
                null,
                "worker-a",
                epoch,
                now.plusSeconds(300),
                now);
        return id;
    }

    @Test
    void takeoverRejectsOldAndFutureEventsAndAppendsIdempotentlyToStream() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_ep_takeover",
                ctx -> {
                    String id = seedRunningRun(ctx, 1L);
                    assertThat(ctx.epochRegistry().register(id, "worker-a", 1L)).isTrue();
                    assertThat(ctx.eventPublisher().publishEphemeral(id, 1L, 1, 1L, "text_delta", "A"))
                            .isTrue();
                    // 同 deltaSequence=1 幂等重试不重复 XADD
                    assertThat(ctx.eventPublisher().publishEphemeral(id, 1L, 1, 1L, "text_delta", "A"))
                            .isTrue();

                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET worker_id = 'worker-b', execution_epoch = 2"
                                            + " WHERE id = ?",
                                    id);
                    assertThat(ctx.epochRegistry().register(id, "worker-b", 2L)).isTrue();
                    for (int i = 0; i < 100; i++) {
                        assertThat(
                                        ctx.eventPublisher()
                                                .publishEphemeral(id, 1L, 1, 2L, "text_delta", "old"))
                                .isFalse();
                    }
                    assertThat(
                                    ctx.eventPublisher()
                                            .publishEphemeral(
                                                    id, 3L, 1, 1L, "text_delta", "future"))
                            .isFalse();
                    assertThat(
                                    ctx.eventPublisher()
                                            .publishEphemeral(
                                                    id, 2L, 1, 1L, "reasoning_delta", "B"))
                            .isTrue();

                    List<MapRecord<String, Object, Object>> entries =
                            ctx.redis()
                                    .opsForStream()
                                    .range(RunStreamProtocol.streamKey(id), Range.unbounded());
                    assertThat(entries).hasSize(4);
                    assertThat(entries.get(1).getValue().get("text")).isEqualTo("A");
                    assertThat(entries.get(3).getValue().get("text")).isEqualTo("B");
                });
    }

    @Test
    void reclaimRevokesOnlyTheReclaimedEpochAndKeepsStreamHistory() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_ep_reclaim",
                ctx -> {
                    String id = seedRunningRun(ctx, 2L);
                    assertThat(ctx.epochRegistry().register(id, "worker-a", 2L)).isTrue();
                    assertThat(
                                    ctx.eventPublisher()
                                            .publishEphemeral(id, 2L, 1, 1L, "text_delta", "保留"))
                            .isTrue();

                    ctx.eventPublisher().applyTerminalRetention(id, 1L);
                    assertThat(
                                    ctx.redis()
                                            .getExpire(
                                                    RunStreamProtocol.streamKey(id),
                                                    TimeUnit.SECONDS))
                            .isEqualTo(-1L);
                    assertThat(
                                    ctx.eventPublisher()
                                            .publishEphemeral(id, 2L, 1, 2L, "text_delta", "保留"))
                            .isTrue();

                    ctx.jdbc().update("UPDATE runs SET status = 'failed' WHERE id = ?", id);
                    ctx.eventPublisher().applyTerminalRetention(id, 2L);

                    assertThat(
                                    ctx.eventPublisher()
                                            .publishEphemeral(id, 2L, 1, 3L, "text_delta", "过期"))
                            .isFalse();
                    assertThat(ctx.epochRegistry().register(id, "worker-a", 2L)).isFalse();
                    assertThat(ctx.redis().opsForStream().size(RunStreamProtocol.streamKey(id)))
                            .isEqualTo(3L);
                    assertThat(
                                    ctx.redis()
                                            .getExpire(
                                                    RunStreamProtocol.streamKey(id),
                                                    TimeUnit.SECONDS))
                            .isPositive();
                    assertThat(
                                    ctx.redis()
                                            .getExpire(
                                                    RunStreamProtocol.metaKey(id),
                                                    TimeUnit.SECONDS))
                            .isPositive();
                });
    }

    @Test
    void missingGateCannotBeCreatedByPublishingOrByAnOldDatabaseOwner() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_ep_gate",
                ctx -> {
                    String id = seedRunningRun(ctx, 1L);
                    assertThat(
                                    ctx.eventPublisher()
                                            .publishEphemeral(
                                                    id, 1L, 1, 1L, "text_delta", "missing"))
                            .isFalse();
                    assertThat(ctx.redis().hasKey(RunStreamProtocol.epochKey(id))).isFalse();
                    assertThat(ctx.epochRegistry().register(id, "worker-a", 1L)).isTrue();
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET worker_id = 'worker-b', execution_epoch = 2"
                                            + " WHERE id = ?",
                                    id);
                    ctx.redis().delete(RunStreamProtocol.epochKey(id));
                    assertThat(ctx.epochRegistry().register(id, "worker-a", 1L)).isFalse();
                    assertThat(ctx.redis().hasKey(RunStreamProtocol.epochKey(id))).isFalse();
                    assertThat(ctx.epochRegistry().register(id, "worker-b", 2L)).isTrue();
                });
    }

    @Test
    void delayedOldRegistrationRechecksOwnershipAfterTheDatabaseRowLock() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_ep_rowlock",
                ctx -> {
                    String id = seedRunningRun(ctx, 1L);
                    try (var connection = ctx.dataSource().getConnection();
                            var lock =
                                    connection.prepareStatement(
                                            "SELECT id FROM runs WHERE id = ? FOR UPDATE")) {
                        connection.setAutoCommit(false);
                        lock.setString(1, id);
                        try (var row = lock.executeQuery()) {
                            assertThat(row.next()).isTrue();
                        }
                        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                            CountDownLatch started = new CountDownLatch(1);
                            var delayed =
                                    executor.submit(
                                            () -> {
                                                started.countDown();
                                                return ctx.epochRegistry()
                                                        .register(id, "worker-a", 1L);
                                            });
                            assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
                            try (var takeover =
                                    connection.prepareStatement(
                                            "UPDATE runs SET worker_id = 'worker-b',"
                                                    + " execution_epoch = 2 WHERE id = ?")) {
                                takeover.setString(1, id);
                                takeover.executeUpdate();
                            }
                            connection.commit();
                            assertThat(delayed.get(3, TimeUnit.SECONDS)).isFalse();
                        }
                    }
                    assertThat(ctx.redis().hasKey(RunStreamProtocol.epochKey(id))).isFalse();
                    assertThat(ctx.epochRegistry().register(id, "worker-b", 2L)).isTrue();
                });
    }

    @Test
    void bigintRegistrationIsMonotonicWithoutLuaFloatingPointRounding() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_ep_bigint",
                ctx -> {
                    long high = 9_007_199_254_740_993L;
                    String id = seedRunningRun(ctx, high);
                    String key = RunStreamProtocol.epochKey(id);
                    assertThat(ctx.epochRegistry().register(id, "worker-a", high)).isTrue();
                    ctx.jdbc().update("UPDATE runs SET execution_epoch = ? WHERE id = ?", high - 1, id);
                    assertThat(ctx.epochRegistry().register(id, "worker-a", high - 1)).isFalse();
                    assertThat(ctx.redis().opsForValue().get(key)).isEqualTo(Long.toString(high));
                    assertThat(
                                    ctx.eventPublisher()
                                            .publishEphemeral(
                                                    id, high - 1, 1, 1L, "text_delta", "old"))
                            .isFalse();
                    assertThat(ctx.redis().getExpire(key, TimeUnit.SECONDS)).isPositive();
                });
    }

    @Test
    void capacityLimitMarksStreamIncompleteAndRetentionSetsTtl() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_ep_cap",
                ctx -> {
                    String id = seedRunningRun(ctx, 1L);
                    RunStreamProperties smallCap =
                            TestProperties.runStream()
                                    .maxPayloadBytesPerRun(1024L)
                                    .build();
                    RunEventPublisher cappedPublisher =
                            new RunEventPublisher(
                                    ctx.runMapper(),
                                    ctx.runEventMapper(),
                                    ctx.redis(),
                                    ctx.clock(),
                                    smallCap);
                    assertThat(ctx.epochRegistry().register(id, "worker-a", 1L)).isTrue();
                    assertThat(cappedPublisher.publishEphemeral(id, 1L, 1, 1L, "text_delta", "ok"))
                            .isTrue();
                    assertThat(
                                    cappedPublisher.publishEphemeral(
                                            id, 1L, 1, 2L, "text_delta", "x".repeat(1024)))
                            .isFalse();
                    assertThat(
                                    ctx.redis()
                                            .opsForHash()
                                            .get(RunStreamProtocol.metaKey(id), "completeness"))
                            .isEqualTo("incomplete");
                    assertThat(
                                    ctx.redis()
                                            .opsForHash()
                                            .get(
                                                    RunStreamProtocol.metaKey(id),
                                                    "incomplete_reason"))
                            .isEqualTo("capacity_exceeded");

                    cappedPublisher.applyTerminalRetention(id);
                    assertThat(
                                    ctx.redis()
                                            .getExpire(
                                                    RunStreamProtocol.streamKey(id),
                                                    TimeUnit.SECONDS))
                            .isPositive();
                    assertThat(
                                    ctx.redis()
                                            .getExpire(
                                                    RunStreamProtocol.metaKey(id),
                                                    TimeUnit.SECONDS))
                            .isPositive();
                });
    }

    @Test
    void expiredLeaseAndNonRunningStatusCannotRegister() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_ep_expired",
                ctx -> {
                    String id = seedRunningRun(ctx, 1L);
                    Instant now = ctx.clock().instant();
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET lease_expires_at = ? WHERE id = ?",
                                    Timestamp.from(now.minusSeconds(1)),
                                    id);
                    assertThat(ctx.epochRegistry().register(id, "worker-a", 1L)).isFalse();
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET status = 'completed', lease_expires_at = ?"
                                            + " WHERE id = ?",
                                    Timestamp.from(now.plusSeconds(300)),
                                    id);
                    assertThat(ctx.epochRegistry().register(id, "worker-a", 1L)).isFalse();
                    assertThat(ctx.redis().hasKey(RunStreamProtocol.epochKey(id))).isFalse();
                });
    }
}
