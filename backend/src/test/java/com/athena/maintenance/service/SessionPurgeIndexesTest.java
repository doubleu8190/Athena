package com.athena.maintenance.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.maintenance.MaintenancePostgresTestSupport;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class SessionPurgeIndexesTest {

    private static final Map<String, String> EXPECTED_INDEXES = Map.of(
            "graph_runs", "ix_graph_runs_session_created",
            "conversation_messages_view", "ix_conv_msg_view_session_branch_seq",
            "tool_call_audit", "ix_tool_call_audit_session_ordinal",
            "skill_executions", "ix_skill_executions_session_id");

    @Test
    void migrationAddsLeadingSessionIdIndexesForPurgeTables() throws Exception {
        MaintenancePostgresTestSupport.withIsolatedSchema("maintenance_purge_indexes", ctx -> {
            JdbcTemplate jdbc = ctx.jdbc();
            for (Map.Entry<String, String> entry : EXPECTED_INDEXES.entrySet()) {
                assertThat(sessionIdLeadingIndexes(jdbc, entry.getKey()))
                        .as("表 %s 需要 session_id 前导索引", entry.getKey())
                        .contains(entry.getValue());
            }
        });
    }

    private static List<String> sessionIdLeadingIndexes(JdbcTemplate jdbc, String table) {
        return jdbc.queryForList(
                "SELECT idx.relname "
                        + "FROM pg_index i "
                        + "JOIN pg_class t ON t.oid = i.indrelid "
                        + "JOIN pg_class idx ON idx.oid = i.indexrelid "
                        + "JOIN pg_namespace n ON n.oid = t.relnamespace "
                        + "JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = i.indkey[0] "
                        + "WHERE n.nspname = current_schema() "
                        + "  AND t.relname = ? "
                        + "  AND a.attname = 'session_id' "
                        + "  AND i.indisvalid",
                String.class,
                table);
    }
}
