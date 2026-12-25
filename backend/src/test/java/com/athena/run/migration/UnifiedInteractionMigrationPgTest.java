package com.athena.run.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

class UnifiedInteractionMigrationPgTest {

    private static final Instant NOW = Instant.parse("2026-12-20T08:00:00Z");

    @Test
    void upgradesLegacyWaitingDataEventsAndRequestsBeforeEnforcingNewConstraints() throws Exception {
        String url = System.getenv("ATHENA_DATABASE_URL");
        String user = System.getenv("ATHENA_DATABASE_USERNAME");
        String password = System.getenv("ATHENA_DATABASE_PASSWORD");
        Assumptions.assumeTrue(url != null && user != null && password != null);
        url = url.replace("//postgres:", "//127.0.0.1:");
        DriverManagerDataSource adminDs = new DriverManagerDataSource(url, user, password);
        JdbcTemplate admin = new JdbcTemplate(adminDs);
        String schema = "uui_migration_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        try {
            String sep = url.contains("?") ? "&" : "?";
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    url + sep + "currentSchema=" + schema + ",public", user, password);
            Flyway.configure()
                    .dataSource(ds)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .target("20")
                    .load()
                    .migrate();
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            seedV20Rows(jdbc, tx);

            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema).target("24").load().migrate();

            assertEquals(
                    List.of(
                            Map.of("id", "r_approval", "status", "waiting_for_user_action"),
                            Map.of("id", "r_done", "status", "completed"),
                            Map.of("id", "r_input", "status", "waiting_for_user_action")),
                    jdbc.queryForList("SELECT id, status FROM runs ORDER BY id"));
            assertEquals(
                    List.of(
                            Map.of("id", "e1", "type", "run_waiting_for_user_action"),
                            Map.of("id", "e2", "type", "run_waiting_for_user_action"),
                            Map.of("id", "e3", "type", "run_started")),
                    jdbc.queryForList("SELECT id, type FROM run_events ORDER BY id"));
            assertEquals(
                    List.of("answer", "decide_tool_approval"),
                    jdbc.queryForList(
                            "SELECT operation FROM run_requests ORDER BY operation", String.class));
            assertEquals(
                    "sysprompt_main_v4",
                    jdbc.queryForObject(
                            "SELECT current_version_id FROM system_prompt_settings WHERE kind = 'main'",
                            String.class));

            jdbc.update(
                    "INSERT INTO run_requests (id, owner_id, session_id, operation, idempotency_key,"
                            + " request_fingerprint, result, created_at)"
                            + " VALUES ('req_new', 'owner', 's_input', 'submit_interactions',"
                            + " 'new-key', 'fp', '{}'::jsonb, ?)",
                    Timestamp.from(NOW));
            assertThrows(
                    DataIntegrityViolationException.class,
                    () -> jdbc.update(
                            "INSERT INTO run_requests (id, owner_id, session_id, operation,"
                                    + " idempotency_key, request_fingerprint, result, created_at)"
                                    + " VALUES ('req_bad', 'owner', 's_input', 'unknown_op',"
                                    + " 'bad-key', 'fp', '{}'::jsonb, ?)",
                            Timestamp.from(NOW)));
            assertThrows(
                    DataIntegrityViolationException.class,
                    () -> jdbc.update("UPDATE runs SET status = 'waiting_for_input' WHERE id = 'r_done'"));

            assertThrows(
                    DataIntegrityViolationException.class,
                    () -> tx.executeWithoutResult(status -> {
                        jdbc.update(
                                "INSERT INTO conversation_messages (id, session_id, role, status,"
                                        + " sequence, parts, run_id, context_turn_id, created_at,"
                                        + " metadata) VALUES ('msg_dup', 's_input', 'user', 'completed',"
                                        + " 2, '[]'::jsonb, 'r_dup', 'turn', ?, '{}'::jsonb)",
                                Timestamp.from(NOW));
                        jdbc.update(
                                "INSERT INTO runs (id, session_id, owner_id, status,"
                                        + " trigger_message_id, context_cutoff_sequence, model_profile_id,"
                                        + " main_prompt_version_id, queued_at, created_at, updated_at)"
                                        + " VALUES ('r_dup', 's_input', 'owner', 'waiting_for_user_action',"
                                        + " 'msg_dup', 1, 'profile', 'sysprompt_main_initial', ?, ?, ?)",
                                Timestamp.from(NOW),
                                Timestamp.from(NOW),
                                Timestamp.from(NOW));
                    }));
        } finally {
            admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private static void seedV20Rows(JdbcTemplate jdbc, TransactionTemplate tx) {
        Timestamp ts = Timestamp.from(NOW);
        tx.executeWithoutResult(status -> {
            jdbc.update(
                    "INSERT INTO users (id, status, auth_provider, created_at, updated_at)"
                            + " VALUES ('owner', 'active', 'mock', ?, ?)",
                    ts,
                    ts);
            jdbc.update(
                    "INSERT INTO llm_providers (id, name, driver_key, base_url, api_key_ciphertext,"
                            + " api_key_nonce, api_key_encryption_key_version, enabled, created_at,"
                            + " updated_at) VALUES ('provider', '迁移测试供应商', 'standard_openai',"
                            + " 'http://localhost/v1', ?::bytea, ?::bytea, 1, true, ?, ?)",
                    new byte[] {1},
                    new byte[] {2},
                    ts,
                    ts);
            jdbc.update(
                    "INSERT INTO llm_model_profile_versions (id, provider_id, name, protocol,"
                            + " base_url, model, context_window_tokens, tokenizer_encoding,"
                            + " max_output_tokens, request_timeout_seconds, execution_timeout_seconds,"
                            + " max_concurrency, created_at, updated_at) VALUES ('profile', 'provider',"
                            + " '迁移测试模型', 'chat_completions', 'http://localhost/v1', 'test-model',"
                            + " 8192, 'cl100k_base', 512, 10, 60, 1, ?, ?)",
                    ts,
                    ts);
            for (String[] item : new String[][] {
                {"s_input", "r_input", "waiting_for_input"},
                {"s_approval", "r_approval", "waiting_for_approval"},
                {"s_done", "r_done", "completed"}
            }) {
                String sid = item[0];
                String rid = item[1];
                jdbc.update(
                        "INSERT INTO sessions (id, owner_id, title, created_at, updated_at)"
                                + " VALUES (?, 'owner', '迁移会话', ?, ?)",
                        sid,
                        ts,
                        ts);
                jdbc.update(
                        "INSERT INTO conversation_messages (id, session_id, role, status, sequence,"
                                + " parts, run_id, context_turn_id, created_at, metadata)"
                                + " VALUES (?, ?, 'user', 'completed', 1, '[]'::jsonb, ?, 'turn', ?,"
                                + " '{}'::jsonb)",
                        "m_" + rid,
                        sid,
                        rid,
                        ts);
                jdbc.update(
                        "INSERT INTO runs (id, session_id, owner_id, status, trigger_message_id,"
                                + " context_cutoff_sequence, model_profile_id, main_prompt_version_id,"
                                + " queued_at, created_at, updated_at)"
                                + " VALUES (?, ?, 'owner', ?, ?, 1, 'profile', 'sysprompt_main_initial',"
                                + " ?, ?, ?)",
                        rid,
                        sid,
                        item[2],
                        "m_" + rid,
                        ts,
                        ts,
                        ts);
            }
            jdbc.update(
                    "INSERT INTO run_events (id, run_id, session_id, sequence, type, created_at,"
                            + " payload) VALUES ('e1', 'r_input', 's_input', 1,"
                            + " 'run_waiting_for_input', ?, '{}'::jsonb)",
                    ts);
            jdbc.update(
                    "INSERT INTO run_events (id, run_id, session_id, sequence, type, created_at,"
                            + " payload) VALUES ('e2', 'r_approval', 's_approval', 1,"
                            + " 'run_waiting_for_approval', ?, '{}'::jsonb)",
                    ts);
            jdbc.update(
                    "INSERT INTO run_events (id, run_id, session_id, sequence, type, created_at,"
                            + " payload) VALUES ('e3', 'r_done', 's_done', 1, 'run_started', ?,"
                            + " '{}'::jsonb)",
                    ts);
            for (String[] request : new String[][] {
                {"req_answer", "answer"}, {"req_approval", "decide_tool_approval"}
            }) {
                jdbc.update(
                        "INSERT INTO run_requests (id, owner_id, session_id, operation,"
                                + " idempotency_key, request_fingerprint, result, created_at)"
                                + " VALUES (?, 'owner', 's_input', ?, ?, 'fp', '{\"ok\":true}'::jsonb, ?)",
                        request[0],
                        request[1],
                        "key-" + request[0],
                        ts);
            }
        });
    }
}
