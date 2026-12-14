package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class RunStreamServiceExtendedTest {

    @Test
    void buildSnapshotPayload_computesRealCompletenessFlagsAndHandlesNotFound() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sse_ext_snap",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            now);

                    assertThatThrownBy(
                                    () ->
                                            ctx.runStreamService()
                                                    .streamRun("ses_1", "usr_1", "missing", null))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("run_not_found");

                    ctx.jdbc()
                            .update(
                                    "INSERT INTO conversation_messages (id, session_id, run_id,"
                                            + " sequence, role, status, context_turn_id, parts,"
                                            + " created_at, completed_at, metadata)"
                                            + " VALUES ('msg_a', 'ses_1', 'run_1', 2, 'assistant',"
                                            + " 'completed', 'turn_a',"
                                            + " '[{\"type\":\"text\",\"text\":\"hello\"}]'::jsonb,"
                                            + " ?, ?, '{}'::jsonb)",
                                    Timestamp.from(now),
                                    Timestamp.from(now));
                    ctx.eventPublisher()
                            .publish("run_1", "ses_1", RunEventType.RUN_COMPLETED, Map.of("ok", true));

                    RunEntity completed =
                            ctx.runMapper().selectByIdSessionOwner("run_1", "ses_1", "usr_1");
                    Map<String, Object> snap =
                            ctx.runStreamService()
                                    .buildSnapshotPayload(
                                            completed,
                                            "ses_1",
                                            "reset",
                                            true,
                                            null,
                                            List.of(),
                                            "strminst_1");
                    assertThat(snap.get("assistant_message_id")).isEqualTo("msg_a");
                    assertThat(snap.get("status")).isEqualTo("completed");
                    assertThat(snap.get("messages_complete")).isEqualTo(true);
                    assertThat(snap.get("events_complete")).isEqualTo(true);

                    SseEmitter emitter =
                            ctx.runStreamService().streamRun("ses_1", "usr_1", "run_1", null);
                    assertThat(emitter).isNotNull();
                });
    }

    @Test
    void streamRun_reconcileWithAndWithoutRedisCompletesOnTerminalTransition() throws Exception {
        Clock clock = Clock.fixed(RunIntegrationTestSupport.DEFAULT_NOW, ZoneOffset.UTC);

        // 1. 无 Redis 时走周期 DB 对账并在转终态后自动结束
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sse_ext_noredis",
                clock,
                props -> {
                    props.getRunStream().setReconcileIntervalMs(60L);
                    props.getRunStream().setReadBlockMs(100L);
                    props.getRunStream().setHeartbeatIntervalMs(10_000L);
                },
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            now);

                    SseEmitter emitter =
                            ctx.runStreamService().streamRun("ses_1", "usr_1", "run_1", null);
                    assertThat(emitter).isNotNull();
                    Thread.sleep(120L);
                    ctx.jdbc().update("UPDATE runs SET status = 'completed' WHERE id = 'run_1'");
                    Thread.sleep(250L);
                });

        // 2. 有 Redis 时通过独立阻塞连接 XREAD，转终态后退出循环并设置保留期 TTL
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_sse_ext_redis",
                clock,
                props -> {
                    props.getRunStream().setReconcileIntervalMs(60L);
                    props.getRunStream().setReadBlockMs(100L);
                    props.getRunStream().setHeartbeatIntervalMs(10_000L);
                },
                ctx -> {
                    Instant now = ctx.clock().instant();
                    String runId = "run_ssered_" + UUID.randomUUID();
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
                            1L,
                            now.plusSeconds(60),
                            now);
                    assertThat(ctx.epochRegistry().register(runId, "worker_1", 1L)).isTrue();

                    SseEmitter emitter =
                            ctx.runStreamService().streamRun("ses_1", "usr_1", runId, null);
                    assertThat(emitter).isNotNull();

                    Thread.sleep(150L);
                    ctx.jdbc().update("UPDATE runs SET status = 'failed' WHERE id = ?", runId);

                    long deadline = System.currentTimeMillis() + 3_000L;
                    Long ttl = -1L;
                    while (System.currentTimeMillis() < deadline) {
                        ttl =
                                ctx.redis()
                                        .getExpire(
                                                RunStreamProtocol.streamKey(runId),
                                                TimeUnit.SECONDS);
                        if (ttl != null && ttl > 0L) {
                            break;
                        }
                        Thread.sleep(50L);
                    }
                    assertThat(ttl).isPositive();
                });
    }
}
