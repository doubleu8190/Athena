package com.athena.graph.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;

class GraphEngineMigrationPgTest {

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.test.requirePostgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_TEST_REQUIRE_POSTGRES";
    private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");

    private static final List<String> EXPECTED_TABLES =
            List.of(
                    "checkpoint_blobs",
                    "checkpoint_writes",
                    "checkpoints",
                    "conversation_messages_view",
                    "graph_artifacts",
                    "graph_definitions",
                    "graph_runs",
                    "graph_store_items",
                    "graph_versions",
                    "interrupt_tickets",
                    "run_step_metrics",
                    "thread_branches",
                    "threads",
                    "tool_call_audit",
                    "tool_effect_ledger");

    @Test
    void migratesGraphEngineTablesAndEnforcesConstraintsAndCascadeDelete() throws Exception {
        DatabaseConfig config = resolveDatabaseConfig();
        if (!ensurePostgresReachable(config)) {
            return;
        }

        DriverManagerDataSource adminDs =
                new DriverManagerDataSource(config.url(), config.username(), config.password());
        JdbcTemplate adminJdbc = new JdbcTemplate(adminDs);
        String schema = "graph_v23_migration_" + UUID.randomUUID().toString().replace("-", "");
        adminJdbc.execute("CREATE SCHEMA " + schema);
        try {
            String sep = config.url().contains("?") ? "&" : "?";
            DriverManagerDataSource ds =
                    new DriverManagerDataSource(
                            config.url() + sep + "currentSchema=" + schema + ",public",
                            config.username(),
                            config.password());
            Flyway.configure()
                    .dataSource(ds)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            JdbcTemplate jdbc = new JdbcTemplate(ds);
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));

            verifyTablesAndSequence(jdbc, schema);
            verifyV25CutoverState(jdbc, schema);
            seedBaseFixtures(jdbc, tx);
            verifyGraphVersionConstraints(jdbc);
            verifyThreadAndBranchConstraints(jdbc, tx);
            verifyGraphRunConcurrencyIndexes(jdbc);
            verifyCheckpointWritesBeforeCheckpointAndCheckpointTree(jdbc, tx);
            verifyArtifactsAndInterruptTickets(jdbc);
            verifyThreadCascadeDelete(jdbc, tx);
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void v34CleansUnreferencedPlaceholdersAndArchivesReferencedOnes() {
        DatabaseConfig config = resolveDatabaseConfig();
        if (!ensurePostgresReachable(config)) {
            return;
        }

        DriverManagerDataSource adminDs =
                new DriverManagerDataSource(config.url(), config.username(), config.password());
        JdbcTemplate adminJdbc = new JdbcTemplate(adminDs);
        String schema = "graph_v34_cleanup_" + UUID.randomUUID().toString().replace("-", "");
        adminJdbc.execute("CREATE SCHEMA " + schema);
        try {
            String sep = config.url().contains("?") ? "&" : "?";
            DriverManagerDataSource ds =
                    new DriverManagerDataSource(
                            config.url() + sep + "currentSchema=" + schema + ",public",
                            config.username(),
                            config.password());
            Flyway.configure()
                    .dataSource(ds)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .target("33")
                    .load()
                    .migrate();

            JdbcTemplate jdbc = new JdbcTemplate(ds);
            Timestamp ts = Timestamp.from(NOW);
            jdbc.update(
                    "INSERT INTO users (id, status, auth_provider, created_at, updated_at)"
                            + " VALUES ('user_v34', 'active', 'mock', ?, ?)",
                    ts,
                    ts);
            jdbc.update(
                    "INSERT INTO graph_definitions (id, slug, name, kind, created_at, updated_at)"
                            + " VALUES ('grd_builtin_actor_critic', 'builtin_actor_critic', 'Actor-Critic', 'CODE', ?, ?),"
                            + " ('grd_builtin_swarm_handoff', 'builtin_swarm_handoff', 'Swarm', 'CODE', ?, ?)",
                    ts,
                    ts,
                    ts,
                    ts);
            jdbc.update(
                    "INSERT INTO graph_versions (id, graph_id, version_no, spec, ir_sha256, status,"
                            + " published_at, created_at, updated_at)"
                            + " VALUES ('grv_builtin_actor_critic_v1', 'grd_builtin_actor_critic', 1, '{}'::jsonb, ?,"
                            + " 'PUBLISHED', ?, ?, ?),"
                            + " ('grv_builtin_swarm_handoff_v1', 'grd_builtin_swarm_handoff', 1, '{}'::jsonb, ?,"
                            + " 'PUBLISHED', ?, ?, ?)",
                    "1".repeat(64),
                    ts,
                    ts,
                    ts,
                    "2".repeat(64),
                    ts,
                    ts,
                    ts);
            jdbc.update(
                    "UPDATE graph_definitions SET active_version_id = 'grv_builtin_actor_critic_v1'"
                            + " WHERE id = 'grd_builtin_actor_critic'");
            jdbc.update(
                    "UPDATE graph_definitions SET active_version_id = 'grv_builtin_swarm_handoff_v1'"
                            + " WHERE id = 'grd_builtin_swarm_handoff'");
            jdbc.update(
                    "INSERT INTO threads (id, owner_id, default_graph_version_id, created_at, updated_at)"
                            + " VALUES ('th_v34', 'user_v34', 'grv_builtin_swarm_handoff_v1', ?, ?)",
                    ts,
                    ts);
            jdbc.update(
                    "INSERT INTO thread_branches (id, thread_id, name, graph_version_id, status, created_at, updated_at)"
                            + " VALUES ('br_v34', 'th_v34', 'main', 'grv_builtin_swarm_handoff_v1', 'ACTIVE', ?, ?)",
                    ts,
                    ts);
            jdbc.update(
                    "INSERT INTO graph_runs (id, thread_id, branch_id, graph_version_id, trigger_type,"
                            + " status, created_at, updated_at)"
                            + " VALUES ('gr_v34', 'th_v34', 'br_v34', 'grv_builtin_swarm_handoff_v1',"
                            + " 'USER_MESSAGE', 'COMPLETED', ?, ?)",
                    ts,
                    ts);

            Flyway.configure()
                    .dataSource(ds)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            assertEquals(
                    0,
                    jdbc.queryForObject(
                            "SELECT COUNT(*) FROM graph_definitions WHERE slug = 'builtin_actor_critic'",
                            Integer.class));
            assertEquals(
                    0,
                    jdbc.queryForObject(
                            "SELECT COUNT(*) FROM graph_versions WHERE id = 'grv_builtin_actor_critic_v1'",
                            Integer.class));
            assertEquals(
                    1,
                    jdbc.queryForObject(
                            "SELECT COUNT(*) FROM graph_definitions WHERE slug = 'builtin_swarm_handoff'"
                                    + " AND active_version_id IS NULL",
                            Integer.class));
            assertEquals(
                    "ARCHIVED",
                    jdbc.queryForObject(
                            "SELECT status FROM graph_versions WHERE id = 'grv_builtin_swarm_handoff_v1'",
                            String.class));
            assertEquals(
                    1,
                    jdbc.queryForObject(
                            "SELECT COUNT(*) FROM graph_runs WHERE id = 'gr_v34'"
                                    + " AND graph_version_id = 'grv_builtin_swarm_handoff_v1'",
                            Integer.class));
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private void verifyTablesAndSequence(JdbcTemplate jdbc, String schema) {
        List<String> actualTables =
                jdbc.queryForList(
                        "SELECT table_name FROM information_schema.tables WHERE table_schema = ?"
                            + " AND table_name IN ("
                            + "'checkpoint_blobs','checkpoint_writes','checkpoints',"
                            + "'conversation_messages_view','graph_artifacts','graph_definitions',"
                            + "'graph_runs','graph_store_items','graph_versions','interrupt_tickets',"
                            + "'run_step_metrics','thread_branches','threads','tool_call_audit','tool_effect_ledger')"
                            + " ORDER BY table_name",
                        String.class,
                        schema);
        assertEquals(EXPECTED_TABLES, actualTables);

        Long seq1 =
                jdbc.queryForObject("SELECT nextval('seq_checkpoint_blob_version')", Long.class);
        Long seq2 =
                jdbc.queryForObject("SELECT nextval('seq_checkpoint_blob_version')", Long.class);
        assertNotNull(seq1);
        assertNotNull(seq2);
        assertTrue(seq1 >= 1L && seq2 > seq1);
    }

    private void verifyV25CutoverState(JdbcTemplate jdbc, String schema) {
        List<String> legacyTables =
                jdbc.queryForList(
                        "SELECT table_name FROM information_schema.tables WHERE table_schema = ?"
                            + " AND table_name IN ("
                            + "'run_input_requests','run_tool_calls','run_events','run_reasoning_rounds',"
                            + "'run_snapshots','session_context_episodes','session_context_ledgers',"
                            + "'session_context_summaries','execution_messages','conversation_messages','runs')",
                        String.class,
                        schema);
        assertEquals(List.of(), legacyTables);

        Integer seededVersion =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM graph_versions WHERE id = 'gv_athena_conversation_v1'"
                            + " AND status = 'PUBLISHED' AND graph_id = 'grd_athena_conversation'",
                        Integer.class);
        assertEquals(1, seededVersion);

        Integer legacySlugCount =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM graph_definitions WHERE slug = 'athena-conversation'",
                        Integer.class);
        assertEquals(0, legacySlugCount);

        Integer unifiedDefCount =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM graph_definitions WHERE id ="
                            + " 'grd_athena_conversation' AND slug = 'athena_conversation' AND name"
                            + " = 'Athena 主对话图'",
                        Integer.class);
        assertEquals(1, unifiedDefCount);
    }

    private void seedBaseFixtures(JdbcTemplate jdbc, TransactionTemplate tx) {
        Timestamp ts = Timestamp.from(NOW);
        tx.executeWithoutResult(status -> {
            jdbc.update(
                    "INSERT INTO users (id, status, auth_provider, created_at, updated_at)"
                            + " VALUES ('user_1', 'active', 'mock', ?, ?)",
                    ts,
                    ts);
            jdbc.update(
                    "INSERT INTO sessions (id, owner_id, created_at, updated_at)"
                            + " VALUES ('sess_1', 'user_1', ?, ?)",
                    ts,
                    ts);
            jdbc.update(
                    "INSERT INTO graph_definitions (id, slug, name, kind, created_by)"
                            + " VALUES ('g_1', 'main_graph', 'Main Graph', 'CODE', 'user_1'),"
                            + " ('g_2', 'other_graph', 'Other Graph', 'DECLARATIVE', 'user_1')");
            jdbc.update(
                    "INSERT INTO graph_versions (id, graph_id, version_no, spec, ir_sha256, status,"
                        + " created_by, published_at) VALUES ('gv_1', 'g_1', 1, '{}'::jsonb, ?,"
                        + " 'PUBLISHED', 'user_1', ?), ('gv_2', 'g_2', 1, '{}'::jsonb, ?, 'DRAFT',"
                        + " 'user_1', NULL)",
                    "a".repeat(64),
                    ts,
                    "b".repeat(64));
            jdbc.update("UPDATE graph_definitions SET active_version_id = 'gv_1' WHERE id = 'g_1'");
        });
    }

    private void verifyGraphVersionConstraints(JdbcTemplate jdbc) {
        assertThrows(
                DataIntegrityViolationException.class,
                () ->
                        jdbc.update(
                                "UPDATE graph_definitions SET active_version_id = 'gv_2' WHERE id ="
                                    + " 'g_1'"));

        assertThrows(
                DataIntegrityViolationException.class,
                () ->
                        jdbc.update(
                                "INSERT INTO graph_versions (id, graph_id, version_no, spec,"
                                    + " ir_sha256, status, published_at) VALUES ('gv_bad', 'g_1',"
                                    + " 2, '{}'::jsonb, ?, 'PUBLISHED', NULL)",
                                "c".repeat(64)));
    }

    private void verifyThreadAndBranchConstraints(JdbcTemplate jdbc, TransactionTemplate tx) {
        tx.executeWithoutResult(status -> {
            jdbc.update(
                    "INSERT INTO threads (id, session_id, owner_id, default_graph_version_id)"
                            + " VALUES ('th_1', 'sess_1', 'user_1', 'gv_1'),"
                            + " ('th_standalone', NULL, 'user_1', 'gv_1'),"
                            + " ('th_standalone_2', NULL, 'user_1', 'gv_1')");
            jdbc.update(
                    "INSERT INTO thread_branches (id, thread_id, name, status)"
                            + " VALUES ('br_main', 'th_1', 'main', 'ACTIVE'),"
                            + " ('br_other', 'th_standalone', 'main', 'ACTIVE')");
            jdbc.update(
                    "INSERT INTO thread_branches (id, thread_id, name, created_from_branch_id,"
                        + " status) VALUES ('br_fork', 'th_1', 'fork', 'br_main', 'EVAL')");
            jdbc.update("UPDATE threads SET active_branch_id = 'br_main' WHERE id = 'th_1'");
        });

        assertThrows(
                DataIntegrityViolationException.class,
                () ->
                        jdbc.update(
                                "INSERT INTO threads (id, session_id, owner_id)"
                                        + " VALUES ('th_dup_sess', 'sess_1', 'user_1')"));

        TransactionSystemException activeBranchViolation =
                assertThrows(
                        TransactionSystemException.class,
                        () ->
                                tx.executeWithoutResult(status ->
                                        jdbc.update(
                                                "UPDATE threads SET active_branch_id = 'br_other'"
                                                    + " WHERE id = 'th_1'")));
        assertTrue(
                activeBranchViolation
                        .getMostSpecificCause()
                        .getMessage()
                        .contains("fk_threads_active_branch"));
    }

    private void verifyGraphRunConcurrencyIndexes(JdbcTemplate jdbc) {
        jdbc.update(
                "INSERT INTO graph_runs (id, thread_id, branch_id, graph_version_id, trigger_type,"
                    + " status) VALUES ('gr_main_1', 'th_1', 'br_main', 'gv_1', 'USER_MESSAGE',"
                    + " 'RUNNING')");
        jdbc.update(
                "INSERT INTO graph_runs (id, thread_id, branch_id, graph_version_id, trigger_type,"
                    + " status) VALUES ('gr_fork_1', 'th_1', 'br_fork', 'gv_1', 'EVAL_REPLAY',"
                    + " 'RUNNING')");

        assertThrows(
                DataIntegrityViolationException.class,
                () ->
                        jdbc.update(
                                "INSERT INTO graph_runs (id, thread_id, branch_id,"
                                    + " graph_version_id, trigger_type, status) VALUES"
                                    + " ('gr_main_2', 'th_1', 'br_main', 'gv_1', 'USER_MESSAGE',"
                                    + " 'QUEUED')"));
    }

    private void verifyCheckpointWritesBeforeCheckpointAndCheckpointTree(
            JdbcTemplate jdbc, TransactionTemplate tx) {
        jdbc.update(
                "INSERT INTO checkpoint_writes (thread_id, checkpoint_ns, checkpoint_id, run_id,"
                        + " superstep, task_id, write_idx, write_kind, channel_name, value)"
                        + " VALUES ('th_1', '', 'ckpt_1', 'gr_main_1', 1, 'task_1', 0,"
                        + " 'CHANNEL_WRITE', 'messages', '{\"delta\":\"hi\"}'::jsonb),"
                        + " ('th_1', '', 'ckpt_1', 'gr_main_1', 1, 'task_1', 1,"
                        + " 'TASK_COMPLETED', '__task__', '{\"status\":\"ok\"}'::jsonb)");

        assertThrows(
                DataIntegrityViolationException.class,
                () ->
                        jdbc.update(
                                "INSERT INTO checkpoint_writes (thread_id, checkpoint_ns,"
                                    + " checkpoint_id, run_id, superstep, task_id, write_idx,"
                                    + " write_kind, channel_name, value) VALUES ('th_1', '',"
                                    + " 'ckpt_1', 'gr_main_1', 1, 'task_2', 0, 'INVALID_KIND',"
                                    + " 'messages', '{}'::jsonb)"));

        jdbc.update(
                "INSERT INTO checkpoint_blobs (thread_id, checkpoint_ns, channel_name, version,"
                        + " codec, schema_version, payload_sha256, byte_size, payload_bytes)"
                        + " VALUES ('th_1', '', 'messages', 1, 'jackson', 1, ?, 2, ?)",
                "d".repeat(64),
                "{}".getBytes(StandardCharsets.UTF_8));

        jdbc.update(
                "INSERT INTO checkpoints (thread_id, checkpoint_ns, checkpoint_id,"
                    + " parent_checkpoint_id, graph_version_id, run_id, superstep, status,"
                    + " channel_versions, versions_seen, next_frontier, metadata) VALUES ('th_1',"
                    + " '', 'ckpt_0', NULL, 'gv_1', 'gr_main_1', 0, 'COMMITTED',"
                    + " '{\"messages\":1}'::jsonb, '{}'::jsonb, '{}'::jsonb, '{}'::jsonb)");
        jdbc.update(
                "INSERT INTO checkpoints (thread_id, checkpoint_ns, checkpoint_id,"
                    + " parent_checkpoint_id, graph_version_id, run_id, superstep, status,"
                    + " channel_versions, versions_seen, next_frontier, metadata) VALUES ('th_1',"
                    + " '', 'ckpt_1', 'ckpt_0', 'gv_1', 'gr_main_1', 1, 'INTERRUPTED',"
                    + " '{\"messages\":1}'::jsonb, '{\"node_a\":{\"messages\":1}}'::jsonb,"
                    + " '{\"sends\":[],\"gotos\":[]}'::jsonb, '{}'::jsonb)");

        TransactionSystemException parentViolation =
                assertThrows(
                        TransactionSystemException.class,
                        () ->
                                tx.executeWithoutResult(status ->
                                        jdbc.update(
                                                "INSERT INTO checkpoints (thread_id, checkpoint_ns,"
                                                    + " checkpoint_id, parent_checkpoint_id,"
                                                    + " graph_version_id, run_id, superstep,"
                                                    + " channel_versions) VALUES ('th_1', '',"
                                                    + " 'ckpt_orphan', 'missing_parent', 'gv_1',"
                                                    + " 'gr_main_1', 2, '{}'::jsonb)")));
        assertTrue(
                parentViolation
                        .getMostSpecificCause()
                        .getMessage()
                        .contains("fk_checkpoints_parent"));
    }

    private void verifyArtifactsAndInterruptTickets(JdbcTemplate jdbc) {
        jdbc.update(
                "INSERT INTO graph_artifacts (id, thread_id, content_sha256, mime_type,"
                        + " byte_size, inline_text, object_key)"
                        + " VALUES ('art_1', 'th_1', ?, 'text/plain', 5, 'hello', NULL)",
                "e".repeat(64));

        assertThrows(
                DataIntegrityViolationException.class,
                () ->
                        jdbc.update(
                                "INSERT INTO graph_artifacts (id, thread_id, content_sha256,"
                                    + " mime_type, byte_size, inline_text, object_key) VALUES"
                                    + " ('art_none', 'th_1', ?, 'text/plain', 0, NULL, NULL)",
                                "1".repeat(64)));

        assertThrows(
                DataIntegrityViolationException.class,
                () ->
                        jdbc.update(
                                "INSERT INTO graph_artifacts (id, thread_id, content_sha256,"
                                    + " mime_type, byte_size, inline_text, object_key) VALUES"
                                    + " ('art_both', 'th_1', ?, 'text/plain', 5, 'hello', 'obj/1')",
                                "2".repeat(64)));

        jdbc.update(
                "INSERT INTO tool_effect_ledger (idempotency_key, thread_id, run_id, checkpoint_ns,"
                        + " tool_id, status, result_ref)"
                        + " VALUES (?, 'th_1', 'gr_main_1', '', 'tool_pay', 'COMMITTED', 'art_1')",
                "f".repeat(64));

        jdbc.update(
                "INSERT INTO interrupt_tickets (id, thread_id, run_id, checkpoint_ns,"
                    + " checkpoint_id, task_id, interrupt_type, routing_policy, assigned_actor_ids,"
                    + " assigned_role_ids, initiator_id, payload, status) VALUES ('tkt_1', 'th_1',"
                    + " 'gr_main_1', '', 'ckpt_1', 'task_1', 'TOOL_APPROVAL',"
                    + " '{\"mode\":\"ROLE_GROUP\"}'::jsonb, ARRAY['user_1'], ARRAY['dept_admin'],"
                    + " 'user_1', '{}'::jsonb, 'PENDING')");

        List<String> matched =
                jdbc.queryForList(
                        "SELECT id FROM interrupt_tickets WHERE status = 'PENDING' AND"
                            + " assigned_actor_ids @> ARRAY['user_1']",
                        String.class);
        assertEquals(List.of("tkt_1"), matched);
    }

    private void verifyThreadCascadeDelete(JdbcTemplate jdbc, TransactionTemplate tx) {
        tx.executeWithoutResult(status -> jdbc.update("DELETE FROM threads WHERE id = 'th_1'"));

        List<String> tables =
                List.of(
                        "thread_branches",
                        "graph_runs",
                        "checkpoints",
                        "checkpoint_blobs",
                        "checkpoint_writes",
                        "graph_artifacts",
                        "interrupt_tickets",
                        "tool_effect_ledger");
        for (String table : tables) {
            Integer count =
                    jdbc.queryForObject(
                            "SELECT COUNT(*) FROM " + table + " WHERE thread_id = 'th_1'",
                            Integer.class);
            assertEquals(0, count, "Expected cascade delete to clear table: " + table);
        }
    }

    private DatabaseConfig resolveDatabaseConfig() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties defaults = Objects.requireNonNull(yaml.getObject());
        StandardEnvironment env = new StandardEnvironment();
        String url = env.resolvePlaceholders(defaults.getProperty("spring.datasource.url"));
        String user = env.resolvePlaceholders(defaults.getProperty("spring.datasource.username"));
        String pass = env.resolvePlaceholders(defaults.getProperty("spring.datasource.password"));
        return new DatabaseConfig(url, user, pass);
    }

    private boolean ensurePostgresReachable(DatabaseConfig config) {
        Properties props = new Properties();
        props.setProperty("user", config.username());
        props.setProperty("password", config.password());
        props.setProperty("connectTimeout", "2");
        props.setProperty("loginTimeout", "2");
        try (Connection ignored = DriverManager.getConnection(config.url(), props)) {
            return true;
        } catch (SQLException e) {
            if (isPostgresRequired()) {
                fail(
                        "PostgreSQL is required for migration test ("
                                + config.url()
                                + "): "
                                + e.getMessage(),
                        e);
            }
            Assumptions.assumeTrue(false, "PostgreSQL unavailable: " + e.getMessage());
            return false;
        }
    }

    private boolean isPostgresRequired() {
        return Boolean.parseBoolean(System.getProperty(REQUIRE_POSTGRES_PROPERTY))
                || "true".equalsIgnoreCase(System.getenv(REQUIRE_POSTGRES_ENV))
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }

    private record DatabaseConfig(String url, String username, String password) {}
}
