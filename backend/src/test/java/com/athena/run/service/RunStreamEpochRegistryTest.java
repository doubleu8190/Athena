package com.athena.run.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.enums.RunStatus;
import com.athena.security.enums.UserRole;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

class RunStreamEpochRegistryTest {

    @Test
    void registersOnlyTheCurrentRunningOwnerWithAnUnexpiredLease() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_epoch_ok",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    String runId = "run_ep_" + UUID.randomUUID();
                    ctx.trackRunRedisKeys(runId);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            runId,
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            0,
                            null,
                            "worker_1",
                            9L,
                            now.plusSeconds(30),
                            now);

                    assertTrue(ctx.epochRegistry().register(runId, "worker_1", 9L));
                    assertEquals(
                            "9",
                            ctx.redis()
                                    .opsForHash()
                                    .get(RunStreamProtocol.metaKey(runId), "execution_epoch"));
                    assertEquals(
                            "complete",
                            ctx.redis()
                                    .opsForHash()
                                    .get(RunStreamProtocol.metaKey(runId), "completeness"));
                });
    }

    @Test
    void refusesStaleOwnerExpiredLeaseAndMissingRedisWithoutRegistering() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_epoch_refuse",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    String runId = "run_ep_ref_" + UUID.randomUUID();
                    ctx.trackRunRedisKeys(runId);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            runId,
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            0,
                            null,
                            "worker_2",
                            10L,
                            now.plusSeconds(30),
                            now);

                    // 陈旧 owner / 旧代次被拒绝
                    assertFalse(ctx.epochRegistry().register(runId, "worker_1", 9L));
                    assertFalse(Boolean.TRUE.equals(ctx.redis().hasKey(RunStreamProtocol.metaKey(runId))));

                    // 租约恰好到期（<= now）被拒绝
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET worker_id = 'worker_1', lease_expires_at = ?"
                                            + " WHERE id = ?",
                                    java.sql.Timestamp.from(now),
                                    runId);
                    assertFalse(ctx.epochRegistry().register(runId, "worker_1", 10L));
                    assertFalse(Boolean.TRUE.equals(ctx.redis().hasKey(RunStreamProtocol.metaKey(runId))));

                    // 无 Redis 实例时安全返回 false
                    RunStreamEpochRegistry noRedis =
                            new RunStreamEpochRegistry(
                                    ctx.runMapper(), (StringRedisTemplate) null, ctx.clock());
                    assertFalse(noRedis.register(runId, "worker_1", 10L));
                });
    }
}
