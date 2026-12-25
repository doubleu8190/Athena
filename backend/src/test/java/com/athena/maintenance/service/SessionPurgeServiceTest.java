package com.athena.maintenance.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.properties.StorageProperties;
import com.athena.maintenance.MaintenancePostgresTestSupport;
import com.athena.storage.ObjectStorageService;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class SessionPurgeServiceTest {

    @Test
    void purgeSessionsByIds_ignoresEmptyInput() {
        SessionPurgeService service =
                new SessionPurgeService(null, new ObjectStorageService(StorageProperties.defaults()));
        assertThat(service.purgeSessionsByIds(null)).isZero();
        assertThat(service.purgeSessionsByIds(List.of())).isZero();
        assertThat(service.purgeSessionsByIds(Arrays.asList("  ", null, ""))).isZero();
    }

    @Test
    void purgeSessionsByIds_deletesRealMinioObjectsOnlyAfterCommit() throws Exception {
        MaintenancePostgresTestSupport.withIsolatedSchema("maintenance_purge", ctx ->
                MaintenancePostgresTestSupport.withRealMinio(storage -> {
                    JdbcTemplate jdbc = ctx.jdbc();
                    Timestamp now = Timestamp.from(Instant.parse("2026-12-11T00:00:00Z"));
                    String runTag = UUID.randomUUID().toString().replace("-", "");
                    String keyA = "session-files/maint-" + runTag + "/a.pdf";
                    String keyExtracted = "session-files-extracted/maint-" + runTag + "/a.txt";
                    String keyKeep = "session-files/maint-" + runTag + "/keep.pdf";

                    storage.putBytes(keyA, "pdf-bytes".getBytes(StandardCharsets.UTF_8), "application/pdf");
                    storage.putBytes(keyExtracted, "extracted-text".getBytes(StandardCharsets.UTF_8), "text/plain");
                    storage.putBytes(keyKeep, "keep-bytes".getBytes(StandardCharsets.UTF_8), "application/pdf");
                    try {
                        jdbc.update(
                                "INSERT INTO users(id, status, auth_provider, created_at, updated_at) "
                                        + "VALUES('u1', 'active', 'mock', ?, ?)",
                                now,
                                now);
                        insertSession(jdbc, "sess_1", "u1", now);
                        insertSession(jdbc, "sess_2", "u1", now);
                        insertSession(jdbc, "sess_keep", "u1", now);

                        insertRunRequest(jdbc, "rr_1", "u1", "sess_1", "ik_1", now);
                        insertRunRequest(jdbc, "rr_keep", "u1", "sess_keep", "ik_keep", now);

                        insertSessionFile(jdbc, "sf_1", "sess_1", "u1", keyA, keyExtracted, "sf_ik_1", now);
                        insertSessionFile(jdbc, "sf_keep", "sess_keep", "u1", keyKeep, null, "sf_ik_keep", now);

                        insertGraphFixtures(ctx.transactionTemplate(), jdbc, "sess_1", "u1", now);
                        insertGraphFixtures(ctx.transactionTemplate(), jdbc, "sess_keep", "u1", now);

                        SessionPurgeService service =
                                new SessionPurgeService(ctx.maintenanceMapper(), storage);

                        Integer deleted =
                                ctx.transactionTemplate()
                                        .execute(
                                                status -> {
                                                    int count =
                                                            service.purgeSessionsByIds(
                                                                    List.of("sess_1", "sess_1", "sess_2"));
                                                    // 事务提交前严禁删除 MinIO 对象，防止回滚后产生悬空引用
                                                    assertThat(storage.stat(keyA)).isNotNull();
                                                    assertThat(storage.stat(keyExtracted)).isNotNull();
                                                    return count;
                                                });

                        assertThat(deleted).isEqualTo(2);
                        assertThat(countById(jdbc, "sessions", "sess_1")).isZero();
                        assertThat(countById(jdbc, "sessions", "sess_2")).isZero();
                        assertThat(countById(jdbc, "sessions", "sess_keep")).isEqualTo(1);
                        assertThat(countById(jdbc, "run_requests", "rr_1")).isZero();
                        assertThat(countById(jdbc, "run_requests", "rr_keep")).isEqualTo(1);
                        assertThat(countById(jdbc, "session_files", "sf_1")).isZero();
                        assertThat(countById(jdbc, "session_files", "sf_keep")).isEqualTo(1);
                        assertThat(countBySession(jdbc, "threads", "sess_1")).isZero();
                        assertThat(countBySession(jdbc, "threads", "sess_keep")).isEqualTo(1);
                        assertThat(countBySession(jdbc, "graph_runs", "sess_1")).isZero();
                        assertThat(countBySession(jdbc, "graph_runs", "sess_keep")).isEqualTo(1);

                        // 事务提交后真实 MinIO 对象被清理，未删除会话的对象完好保留
                        assertThat(storage.stat(keyA)).isNull();
                        assertThat(storage.stat(keyExtracted)).isNull();
                        assertThat(storage.stat(keyKeep)).isNotNull();
                    } finally {
                        storage.delete(keyA);
                        storage.delete(keyExtracted);
                        storage.delete(keyKeep);
                    }
                }));
    }

    @Test
    void purgeSessionsByIds_preservesRealMinioObjectsOnRollback() throws Exception {
        MaintenancePostgresTestSupport.withIsolatedSchema("maintenance_purge_rb", ctx ->
                MaintenancePostgresTestSupport.withRealMinio(storage -> {
                    JdbcTemplate jdbc = ctx.jdbc();
                    Timestamp now = Timestamp.from(Instant.parse("2026-12-11T00:00:00Z"));
                    String runTag = UUID.randomUUID().toString().replace("-", "");
                    String keyRollback = "session-files/maint-" + runTag + "/rollback.pdf";

                    storage.putBytes(
                            keyRollback, "rollback-bytes".getBytes(StandardCharsets.UTF_8), "application/pdf");
                    try {
                        jdbc.update(
                                "INSERT INTO users(id, status, auth_provider, created_at, updated_at) "
                                        + "VALUES('u1', 'active', 'mock', ?, ?)",
                                now,
                                now);
                        insertSession(jdbc, "sess_rb", "u1", now);
                        insertSessionFile(jdbc, "sf_rb", "sess_rb", "u1", keyRollback, null, "sf_ik_rb", now);

                        SessionPurgeService service =
                                new SessionPurgeService(ctx.maintenanceMapper(), storage);

                        ctx.transactionTemplate()
                                .executeWithoutResult(
                                        status -> {
                                            int count = service.purgeSessionsByIds(List.of("sess_rb"));
                                            assertThat(count).isEqualTo(1);
                                            assertThat(storage.stat(keyRollback)).isNotNull();
                                            status.setRollbackOnly();
                                        });

                        assertThat(countById(jdbc, "sessions", "sess_rb")).isEqualTo(1);
                        assertThat(countById(jdbc, "session_files", "sf_rb")).isEqualTo(1);
                        assertThat(storage.stat(keyRollback)).isNotNull();
                    } finally {
                        storage.delete(keyRollback);
                    }
                }));
    }

    @Test
    void purgeSessionsByIds_deletesRunChildrenWithoutCrossSessionImpact() throws Exception {
        MaintenancePostgresTestSupport.withIsolatedSchema("maintenance_purge_children", ctx -> {
            JdbcTemplate jdbc = ctx.jdbc();
            Timestamp now = Timestamp.from(Instant.parse("2026-12-11T00:00:00Z"));

            jdbc.update(
                    "INSERT INTO users(id, status, auth_provider, created_at, updated_at) "
                            + "VALUES('u1', 'active', 'mock', ?, ?)",
                    now,
                    now);
            insertSession(jdbc, "sess_1", "u1", now);
            insertSession(jdbc, "sess_keep", "u1", now);
            insertGraphFixtures(ctx.transactionTemplate(), jdbc, "sess_1", "u1", now);
            insertGraphFixtures(ctx.transactionTemplate(), jdbc, "sess_keep", "u1", now);
            insertSkillFixtures(jdbc, now);
            insertRunChildren(jdbc, "sess_1", now);
            insertRunChildren(jdbc, "sess_keep", now);

            SessionPurgeService service =
                    new SessionPurgeService(
                            ctx.maintenanceMapper(),
                            new ObjectStorageService(StorageProperties.defaults()));

            Integer deleted =
                    ctx.transactionTemplate()
                            .execute(status -> service.purgeSessionsByIds(List.of("sess_1")));

            assertThat(deleted).isEqualTo(1);
            for (String table :
                    List.of(
                            "threads",
                            "graph_runs",
                            "conversation_messages_view",
                            "tool_call_audit",
                            "skill_executions")) {
                assertThat(countBySession(jdbc, table, "sess_1"))
                        .as("表 %s 中待清理会话的残留", table)
                        .isZero();
                assertThat(countBySession(jdbc, table, "sess_keep"))
                        .as("表 %s 中保留会话的数据", table)
                        .isEqualTo(1);
            }
        });
    }

    private static void insertSession(JdbcTemplate jdbc, String id, String ownerId, Timestamp ts) {
        jdbc.update(
                "INSERT INTO sessions(id, owner_id, title, origin, created_at, updated_at) "
                        + "VALUES(?, ?, ?, 'user', ?, ?)",
                id,
                ownerId,
                "Title " + id,
                ts,
                ts);
    }

    private static void insertRunRequest(
            JdbcTemplate jdbc, String id, String ownerId, String sessionId, String key, Timestamp ts) {
        jdbc.update(
                "INSERT INTO run_requests(id, owner_id, session_id, operation, idempotency_key, "
                        + "request_fingerprint, result, created_at) "
                        + "VALUES(?, ?, ?, 'submit', ?, 'fp_1', '{}'::jsonb, ?)",
                id,
                ownerId,
                sessionId,
                key,
                ts);
    }

    private static void insertSessionFile(
            JdbcTemplate jdbc,
            String id,
            String sessionId,
            String ownerId,
            String objectKey,
            String extractedKey,
            String idempotencyKey,
            Timestamp ts) {
        String extractionStatus = extractedKey != null ? "ready" : "none";
        Long extractedBytes = extractedKey != null ? 128L : null;
        jdbc.update(
                "INSERT INTO session_files(id, session_id, owner_id, source, filename, mime_type, "
                        + "size_bytes, content_sha256, object_key, idempotency_key, "
                        + "request_fingerprint, extraction_status, extracted_text_object_key, "
                        + "extracted_text_bytes, created_at) "
                        + "VALUES(?, ?, ?, 'upload', 'a.pdf', 'application/pdf', 1024, ?, ?, ?, "
                        + "'fp_file', ?, ?, ?, ?)",
                id,
                sessionId,
                ownerId,
                "0".repeat(64),
                objectKey,
                idempotencyKey,
                extractionStatus,
                extractedKey,
                extractedBytes,
                ts);
    }

    private static void insertGraphFixtures(
            org.springframework.transaction.support.TransactionTemplate tx,
            JdbcTemplate jdbc,
            String sessionId,
            String ownerId,
            Timestamp ts) {
        String threadId = "thr_" + sessionId;
        String branchId = "br_" + sessionId;
        String runId = "run_" + sessionId;
        tx.executeWithoutResult(
                status -> {
                    jdbc.update(
                            "INSERT INTO threads (id, session_id, owner_id, default_graph_version_id,"
                                    + " created_at, updated_at)"
                                    + " VALUES (?, ?, ?, 'gv_athena_conversation_v1', ?, ?)",
                            threadId,
                            sessionId,
                            ownerId,
                            ts,
                            ts);
                    jdbc.update(
                            "INSERT INTO thread_branches (id, thread_id, name, status,"
                                    + " created_at, updated_at)"
                                    + " VALUES (?, ?, 'main', 'ACTIVE', ?, ?)",
                            branchId,
                            threadId,
                            ts,
                            ts);
                    jdbc.update(
                            "UPDATE threads SET active_branch_id = ? WHERE id = ?",
                            branchId,
                            threadId);
                    jdbc.update(
                            "INSERT INTO graph_runs (id, thread_id, branch_id, graph_version_id,"
                                    + " session_id, owner_id, origin, trigger_type, trigger_payload,"
                                    + " status, execution_epoch, max_attempts, usage,"
                                    + " queued_at, created_at, updated_at)"
                                    + " VALUES (?, ?, ?, 'gv_athena_conversation_v1', ?, ?,"
                                    + " 'user', 'USER_MESSAGE', '{}'::jsonb, 'COMPLETED', 1, 3,"
                                    + " '{}'::jsonb, ?, ?, ?)",
                            runId,
                            threadId,
                            branchId,
                            sessionId,
                            ownerId,
                            ts,
                            ts,
                            ts);
                });
    }

    private static void insertSkillFixtures(JdbcTemplate jdbc, Timestamp ts) {
        jdbc.update(
                "INSERT INTO skills (id, slug, visibility_scope, created_at, updated_at) "
                        + "VALUES ('skill_purge', 'skill-purge', 'company', ?, ?)",
                ts,
                ts);
        jdbc.update(
                "INSERT INTO skill_versions (id, skill_id, ordinal, label, guide, manifest, "
                        + "package_sha256, dependency_requirements, dependency_check, "
                        + "request_operation, idempotency_key, request_fingerprint, created_at) "
                        + "VALUES ('skillver_purge', 'skill_purge', 1, 'v1', 'guide', "
                        + "'{}'::jsonb, ?, '{}'::jsonb, '{}'::jsonb, 'import', "
                        + "'ik_skillver_purge', 'fp_skillver_purge', ?)",
                "0".repeat(64),
                ts);
    }

    private static void insertRunChildren(JdbcTemplate jdbc, String sessionId, Timestamp ts) {
        String threadId = "thr_" + sessionId;
        String branchId = "br_" + sessionId;
        String runId = "run_" + sessionId;
        String toolCallId = "tc_" + sessionId;
        jdbc.update(
                "INSERT INTO conversation_messages_view (id, thread_id, branch_id, run_id,"
                        + " session_id, checkpoint_id, sequence, role, status, parts, metadata,"
                        + " created_at)"
                        + " VALUES (?, ?, ?, ?, ?, 'ckpt_1', 1, 'USER', 'COMPLETED', '[]'::jsonb,"
                        + " '{}'::jsonb, ?)",
                "msg_" + sessionId,
                threadId,
                branchId,
                runId,
                sessionId,
                ts);
        jdbc.update(
                "INSERT INTO tool_call_audit (id, thread_id, branch_id, run_id, session_id,"
                        + " checkpoint_ns, checkpoint_id, tool_id, protocol_tool_call_id,"
                        + " function_name, tool_kind, ordinal, proposed_arguments, status, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, '', 'ckpt_1', 'read_file', ?, 'read_file',"
                        + " 'builtin', 1, '{}'::jsonb, 'COMPLETED', ?)",
                toolCallId,
                threadId,
                branchId,
                runId,
                sessionId,
                "ptc_" + sessionId,
                ts);
        jdbc.update(
                "INSERT INTO skill_executions (id, run_id, session_id, tool_call_id, skill_id, "
                        + "skill_version_id, script_path, input_file_ids, parameters_sha256, "
                        + "python_version, dependency_check, status, result_artifacts, created_at) "
                        + "VALUES (?, ?, ?, ?, 'skill_purge', 'skillver_purge', 'scripts/main.py', "
                        + "'[]'::jsonb, ?, '3.12', '{}'::jsonb, 'succeeded', '[]'::jsonb, ?)",
                "se_" + sessionId,
                runId,
                sessionId,
                toolCallId,
                "0".repeat(64),
                ts);
    }

    private static int countById(JdbcTemplate jdbc, String table, String id) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE id = ?", Integer.class, id);
        return count != null ? count : 0;
    }

    private static int countBySession(JdbcTemplate jdbc, String table, String sessionId) {
        Integer count =
                jdbc.queryForObject(
                        "SELECT count(*) FROM " + table + " WHERE session_id = ?",
                        Integer.class,
                        sessionId);
        return count != null ? count : 0;
    }
}
