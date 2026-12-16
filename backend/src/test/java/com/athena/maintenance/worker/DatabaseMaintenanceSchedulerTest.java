package com.athena.maintenance.worker;


import com.athena.config.TestProperties;
import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.properties.MaintenanceWorkerProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.maintenance.MaintenancePostgresTestSupport;
import com.athena.maintenance.service.SessionPurgeService;
import com.athena.memory.client.MemoryQdrantClient.MemoryPoint;
import com.athena.memory.client.MemoryQdrantClient.ScrolledMemoryPoint;
import com.athena.storage.ObjectStorageService;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class DatabaseMaintenanceSchedulerTest {

    @Test
    void startAndStop_exposesRunningStateAndConfig() {
        MaintenanceWorkerProperties config =
                TestProperties.maintenanceWorker()
                        .initialDelaySeconds(120)
                        .intervalSeconds(60)
                        .build();
        Clock clock = Clock.fixed(Instant.parse("2026-12-11T00:00:00Z"), ZoneOffset.UTC);

        DatabaseMaintenanceScheduler scheduler =
                new DatabaseMaintenanceScheduler(null, null, null, null, config, clock);

        assertThat(scheduler.isRunning()).isFalse();
        assertThat(scheduler.getConfig()).isSameAs(config);
        assertThat(scheduler.getConfig().initialDelaySeconds()).isEqualTo(120L);

        scheduler.start();
        try {
            assertThat(scheduler.isRunning()).isTrue();
        } finally {
            scheduler.stop();
        }
        assertThat(scheduler.isRunning()).isFalse();
    }

    @Test
    void runMaintenanceCycle_purgesExpiredRecordsAndReconcilesRealQdrantOrphans() throws Exception {
        MaintenancePostgresTestSupport.withIsolatedSchema("maintenance_scheduler", ctx ->
                MaintenancePostgresTestSupport.withIsolatedQdrantCollection("maint_ok", qdrant -> {
                    Instant now = Instant.parse("2026-12-11T00:00:00Z");
                    seedFixtures(ctx.jdbc(), qdrant.qdrantClient(), now);

                    MaintenanceWorkerProperties config =
                            TestProperties.maintenanceWorker()
                                    .batchSize(50)
                                    .build();
                    SessionPurgeService purgeService =
                            new SessionPurgeService(
                                    ctx.maintenanceMapper(),
                                    new ObjectStorageService(StorageProperties.defaults()));
                    Clock clock = Clock.fixed(now, ZoneOffset.UTC);

                    DatabaseMaintenanceScheduler scheduler =
                            new DatabaseMaintenanceScheduler(
                                    ctx.maintenanceMapper(),
                                    purgeService,
                                    qdrant.memoryIndexService(),
                                    ctx.userMemoryMapper(),
                                    config,
                                    clock);
                    scheduler.runMaintenanceCycle();

                    JdbcTemplate jdbc = ctx.jdbc();
                    assertThat(countById(jdbc, "auth_sessions", "as_exp")).isZero();
                    assertThat(countById(jdbc, "auth_sessions", "as_rev")).isZero();
                    assertThat(countById(jdbc, "auth_sessions", "as_keep")).isEqualTo(1);

                    assertThat(countById(jdbc, "run_requests", "rr_old")).isZero();
                    assertThat(countById(jdbc, "run_requests", "rr_keep")).isEqualTo(1);
                    assertThat(countKnowledgeRequests(jdbc, "kr_old")).isZero();
                    assertThat(countKnowledgeRequests(jdbc, "kr_keep")).isEqualTo(1);

                    assertThat(countById(jdbc, "sessions", "sess_del_old")).isZero();
                    assertThat(countById(jdbc, "sessions", "sess_eval_old")).isZero();
                    assertThat(countById(jdbc, "sessions", "sess_active")).isEqualTo(1);
                    assertThat(countById(jdbc, "sessions", "sess_del_recent")).isEqualTo(1);
                    assertThat(countById(jdbc, "sessions", "sess_eval_recent")).isEqualTo(1);

                    List<String> remainingMemoryIds =
                            qdrant.qdrantClient().scrollPoints(null, 50).points().stream()
                                    .map(ScrolledMemoryPoint::memoryId)
                                    .toList();
                    assertThat(remainingMemoryIds).containsExactly("mem_live");
                }));
    }

    @Test
    void runMaintenanceCycle_isolatesAuthSessionFailureAndContinuesRemainingStages() throws Exception {
        MaintenancePostgresTestSupport.withIsolatedSchema("maintenance_stage_iso", ctx ->
                MaintenancePostgresTestSupport.withIsolatedQdrantCollection("maint_iso", qdrant -> {
                    Instant now = Instant.parse("2026-12-11T00:00:00Z");
                    JdbcTemplate jdbc = ctx.jdbc();
                    seedFixtures(jdbc, qdrant.qdrantClient(), now);

                    // 在隔离 Schema 内用真实 PostgreSQL 触发器注入第一阶段删除异常，验证后续阶段不受阻断
                    jdbc.execute(
                            "CREATE FUNCTION fail_auth_session_delete() RETURNS trigger "
                                    + "LANGUAGE plpgsql AS $$ "
                                    + "BEGIN RAISE EXCEPTION 'simulated auth_sessions delete failure'; END; $$");
                    jdbc.execute(
                            "CREATE TRIGGER trg_fail_auth_session_delete "
                                    + "BEFORE DELETE ON auth_sessions "
                                    + "FOR EACH ROW EXECUTE FUNCTION fail_auth_session_delete()");

                    MaintenanceWorkerProperties config =
                            TestProperties.maintenanceWorker()
                                    .batchSize(50)
                                    .build();
                    SessionPurgeService purgeService =
                            new SessionPurgeService(
                                    ctx.maintenanceMapper(),
                                    new ObjectStorageService(StorageProperties.defaults()));
                    Clock clock = Clock.fixed(now, ZoneOffset.UTC);

                    DatabaseMaintenanceScheduler scheduler =
                            new DatabaseMaintenanceScheduler(
                                    ctx.maintenanceMapper(),
                                    purgeService,
                                    qdrant.memoryIndexService(),
                                    ctx.userMemoryMapper(),
                                    config,
                                    clock);
                    scheduler.runMaintenanceCycle();

                    // 第一阶段受触发器阻断，过期 auth_sessions 保留
                    assertThat(countById(jdbc, "auth_sessions", "as_exp")).isEqualTo(1);
                    assertThat(countById(jdbc, "auth_sessions", "as_rev")).isEqualTo(1);

                    // 后续幂等记录、软删会话、孤儿评测会话及真实 Qdrant 对账阶段全部继续完成
                    assertThat(countById(jdbc, "run_requests", "rr_old")).isZero();
                    assertThat(countById(jdbc, "run_requests", "rr_keep")).isEqualTo(1);
                    assertThat(countKnowledgeRequests(jdbc, "kr_old")).isZero();
                    assertThat(countKnowledgeRequests(jdbc, "kr_keep")).isEqualTo(1);
                    assertThat(countById(jdbc, "sessions", "sess_del_old")).isZero();
                    assertThat(countById(jdbc, "sessions", "sess_eval_old")).isZero();
                    assertThat(countById(jdbc, "sessions", "sess_active")).isEqualTo(1);

                    List<String> remainingMemoryIds =
                            qdrant.qdrantClient().scrollPoints(null, 50).points().stream()
                                    .map(ScrolledMemoryPoint::memoryId)
                                    .toList();
                    assertThat(remainingMemoryIds).containsExactly("mem_live");
                }));
    }

    private static void seedFixtures(
            JdbcTemplate jdbc,
            com.athena.memory.client.MemoryQdrantClient qdrantClient,
            Instant now) {
        Timestamp nowTs = Timestamp.from(now);
        Timestamp oldTs = Timestamp.from(now.minus(Duration.ofDays(40)));
        Timestamp recentTs = Timestamp.from(now.minus(Duration.ofDays(2)));
        Timestamp futureTs = Timestamp.from(now.plus(Duration.ofDays(7)));

        jdbc.update(
                "INSERT INTO users(id, status, auth_provider, created_at, updated_at) "
                        + "VALUES('u1', 'active', 'mock', ?, ?)",
                oldTs,
                oldTs);

        jdbc.update(
                "INSERT INTO auth_sessions(id, user_id, token_sha256, expires_at, revoked_at, created_at) "
                        + "VALUES('as_exp', 'u1', ?, ?, NULL, ?)",
                "a".repeat(64),
                oldTs,
                oldTs);
        jdbc.update(
                "INSERT INTO auth_sessions(id, user_id, token_sha256, expires_at, revoked_at, created_at) "
                        + "VALUES('as_rev', 'u1', ?, ?, ?, ?)",
                "b".repeat(64),
                futureTs,
                oldTs,
                oldTs);
        jdbc.update(
                "INSERT INTO auth_sessions(id, user_id, token_sha256, expires_at, revoked_at, created_at) "
                        + "VALUES('as_keep', 'u1', ?, ?, NULL, ?)",
                "c".repeat(64),
                futureTs,
                recentTs);

        jdbc.update(
                "INSERT INTO sessions(id, owner_id, title, origin, created_at, updated_at, deleted_at) "
                        + "VALUES('sess_active', 'u1', 'Active', 'user', ?, ?, NULL)",
                oldTs,
                nowTs);
        jdbc.update(
                "INSERT INTO sessions(id, owner_id, title, origin, created_at, updated_at, deleted_at) "
                        + "VALUES('sess_del_old', 'u1', 'OldDel', 'user', ?, ?, ?)",
                oldTs,
                oldTs,
                oldTs);
        jdbc.update(
                "INSERT INTO sessions(id, owner_id, title, origin, created_at, updated_at, deleted_at) "
                        + "VALUES('sess_del_recent', 'u1', 'RecentDel', 'user', ?, ?, ?)",
                recentTs,
                recentTs,
                recentTs);
        jdbc.update(
                "INSERT INTO sessions(id, owner_id, title, origin, eval_trial_id, created_at, updated_at) "
                        + "VALUES('sess_eval_old', 'u1', 'OldEval', 'eval', NULL, ?, ?)",
                oldTs,
                oldTs);
        jdbc.update(
                "INSERT INTO sessions(id, owner_id, title, origin, eval_trial_id, created_at, updated_at) "
                        + "VALUES('sess_eval_recent', 'u1', 'RecentEval', 'eval', NULL, ?, ?)",
                Timestamp.from(now.minus(Duration.ofHours(1))),
                Timestamp.from(now.minus(Duration.ofHours(1))));

        jdbc.update(
                "INSERT INTO run_requests(id, owner_id, session_id, operation, idempotency_key, "
                        + "request_fingerprint, result, created_at) "
                        + "VALUES('rr_old', 'u1', 'sess_active', 'submit', 'ik_old', 'fp1', '{}'::jsonb, ?)",
                oldTs);
        jdbc.update(
                "INSERT INTO run_requests(id, owner_id, session_id, operation, idempotency_key, "
                        + "request_fingerprint, result, created_at) "
                        + "VALUES('rr_keep', 'u1', 'sess_active', 'submit', 'ik_keep', 'fp2', '{}'::jsonb, ?)",
                recentTs);
        jdbc.update(
                "INSERT INTO knowledge_requests(owner_id, operation, idempotency_key, "
                        + "request_fingerprint, document_id, version_id, created_at) "
                        + "VALUES('u1', 'create', 'kr_old', 'fp1', 'doc1', 'ver1', ?)",
                oldTs);
        jdbc.update(
                "INSERT INTO knowledge_requests(owner_id, operation, idempotency_key, "
                        + "request_fingerprint, document_id, version_id, created_at) "
                        + "VALUES('u1', 'create', 'kr_keep', 'fp2', 'doc1', 'ver2', ?)",
                recentTs);

        jdbc.update(
                "INSERT INTO user_memories(id, user_id, scope, project_id, category, pinned, "
                        + "content, source, created_at, updated_at) "
                        + "VALUES('mem_live', 'u1', 'personal', NULL, 'fact', false, "
                        + "'live memory', 'manual', ?, ?)",
                recentTs,
                recentTs);

        qdrantClient.upsert(
                new MemoryPoint(
                        "mem_live", "u1", "personal", null, "fact", false, "live memory", null));
        qdrantClient.upsert(
                new MemoryPoint(
                        "mem_orphan", "u1", "personal", null, "fact", false, "orphan memory", null));
    }

    private static int countById(JdbcTemplate jdbc, String table, String id) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE id = ?", Integer.class, id);
        return count != null ? count : 0;
    }

    private static int countKnowledgeRequests(JdbcTemplate jdbc, String idempotencyKey) {
        Integer count =
                jdbc.queryForObject(
                        "SELECT count(*) FROM knowledge_requests WHERE idempotency_key = ?",
                        Integer.class,
                        idempotencyKey);
        return count != null ? count : 0;
    }
}
