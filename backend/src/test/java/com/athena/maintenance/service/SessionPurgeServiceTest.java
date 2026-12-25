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

                        insertContextV2Rows(ctx.transactionTemplate(), jdbc, "sess_1", "u1", "led_1", "ep_1", now);
                        insertContextV2Rows(ctx.transactionTemplate(), jdbc, "sess_keep", "u1", "led_keep", "ep_keep", now);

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
                        assertThat(countById(jdbc, "session_context_ledgers", "led_1")).isZero();
                        assertThat(countById(jdbc, "session_context_ledgers", "led_keep")).isEqualTo(1);
                        assertThat(countById(jdbc, "session_context_episodes", "ep_1")).isZero();
                        assertThat(countById(jdbc, "session_context_episodes", "ep_keep")).isEqualTo(1);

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
            insertContextV2Rows(ctx.transactionTemplate(), jdbc, "sess_1", "u1", "led_1", "ep_1", now);
            insertContextV2Rows(
                    ctx.transactionTemplate(), jdbc, "sess_keep", "u1", "led_keep", "ep_keep", now);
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
                    List.of("run_events", "run_input_requests", "run_tool_calls", "skill_executions")) {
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

    private static void insertContextV2Rows(
            org.springframework.transaction.support.TransactionTemplate tx,
            JdbcTemplate jdbc,
            String sessionId,
            String ownerId,
            String ledgerId,
            String episodeId,
            Timestamp ts) {
        jdbc.update(
                "INSERT INTO llm_providers (id, name, driver_key, base_url, api_key_ciphertext,"
                        + " api_key_nonce, api_key_encryption_key_version, enabled, created_at, updated_at)"
                        + " VALUES ('llmprov_purge', 'Purge Test Provider', 'standard_openai',"
                        + " 'http://localhost/v1', ?::bytea, ?::bytea, 1, true, ?, ?)"
                        + " ON CONFLICT (id) DO NOTHING",
                new byte[] {1},
                new byte[] {2},
                ts,
                ts);
        jdbc.update(
                "INSERT INTO llm_model_profile_versions (id, provider_id, name, protocol, base_url, model,"
                        + " context_window_tokens, tokenizer_encoding, max_output_tokens,"
                        + " request_timeout_seconds, execution_timeout_seconds, max_concurrency,"
                        + " created_at, updated_at) VALUES ('prof_purge', 'llmprov_purge', 'P',"
                        + " 'chat_completions', 'http://localhost/v1', 'm', 128000, 'o200k_base',"
                        + " 4096, 60, 180, 4, ?, ?)"
                        + " ON CONFLICT (id) DO NOTHING",
                ts,
                ts);
        jdbc.update(
                "INSERT INTO llm_compression_policy_versions (id, compression_model_profile_id,"
                        + " trigger_tokens, trigger_ratio, recent_ratio, recent_token_cap,"
                        + " summary_ratio, summary_token_cap, created_at)"
                        + " VALUES ('pol_purge', 'prof_purge', 1000, 0.75, 0.25, 200, 0.15, 200, ?)"
                        + " ON CONFLICT (id) DO NOTHING",
                ts);
        String runId = "run_" + sessionId;
        String msgId = "msg_" + sessionId;
        tx.executeWithoutResult(
                status -> {
                    jdbc.update(
                            "INSERT INTO runs (id, session_id, owner_id, status,"
                                    + " trigger_message_id, context_cutoff_sequence,"
                                    + " model_profile_id, main_prompt_version_id,"
                                    + " queued_at,"
                                    + " created_at, updated_at)"
                                    + " VALUES (?, ?, ?, 'completed', ?, 0, 'prof_purge',"
                                    + " 'sysprompt_main_initial', ?, ?, ?)",
                            runId,
                            sessionId,
                            ownerId,
                            msgId,
                            ts,
                            ts,
                            ts);
                    jdbc.update(
                            "INSERT INTO conversation_messages (id, session_id, role, status,"
                                    + " sequence, parts, run_id, context_turn_id, created_at,"
                                    + " metadata)"
                                    + " VALUES (?, ?, 'user', 'completed', 1, '[]'::jsonb, ?,"
                                    + " 'turn_1', ?, '{}'::jsonb)",
                            msgId,
                            sessionId,
                            runId,
                            ts);
                });
        jdbc.update(
                "INSERT INTO session_context_ledgers (id, session_id, owner_id,"
                        + " covered_through_sequence, ledger_json, token_count, run_id,"
                        + " idempotency_key, policy_version_id, created_at)"
                        + " VALUES (?, ?, ?, 1, '{}'::jsonb, 16, ?, ?, 'pol_purge', ?)",
                ledgerId,
                sessionId,
                ownerId,
                runId,
                "ik_" + ledgerId,
                ts);
        jdbc.update(
                "INSERT INTO session_context_episodes (id, session_id, owner_id, level,"
                        + " start_seq, end_seq, payload_json, token_count, verification_status,"
                        + " run_id, created_at)"
                        + " VALUES (?, ?, ?, 0, 1, 1, '{}'::jsonb, 16, 'verified', ?, ?)",
                episodeId,
                sessionId,
                ownerId,
                runId,
                ts);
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
        String runId = "run_" + sessionId;
        String executionMessageId = "em_" + sessionId;
        String toolCallId = "tc_" + sessionId;
        jdbc.update(
                "INSERT INTO execution_messages (id, session_id, run_id, thread_id, sequence, "
                        + "role, parts, created_at, metadata) "
                        + "VALUES (?, ?, ?, 'thread_1', 1, 'user', '[]'::jsonb, ?, '{}'::jsonb)",
                executionMessageId,
                sessionId,
                runId,
                ts);
        jdbc.update(
                "INSERT INTO run_tool_calls (id, run_id, session_id, protocol_tool_call_id, "
                        + "ordinal, function_name, execution_epoch, status, call_message_id) "
                        + "VALUES (?, ?, ?, ?, 1, 'read_file', 1, 'completed', ?)",
                toolCallId,
                runId,
                sessionId,
                "ptc_" + sessionId,
                executionMessageId);
        jdbc.update(
                "INSERT INTO run_input_requests (id, run_id, session_id, question_message_id, "
                        + "status, created_at) VALUES (?, ?, ?, ?, 'closed', ?)",
                "ir_" + sessionId,
                runId,
                sessionId,
                "msg_" + sessionId,
                ts);
        jdbc.update(
                "INSERT INTO run_events (id, run_id, session_id, sequence, type, created_at, "
                        + "payload) VALUES (?, ?, ?, 1, 'run.started', ?, '{}'::jsonb)",
                "ev_" + sessionId,
                runId,
                sessionId,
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
