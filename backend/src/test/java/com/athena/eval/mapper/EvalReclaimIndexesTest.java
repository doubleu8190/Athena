package com.athena.eval.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.eval.EvalIntegrationTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class EvalReclaimIndexesTest {

    @Test
    void migrationAddsPartialIndexesForEvalClaimsAndOrphanReclaim() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg("eval_reclaim_indexes", ctx -> {
            JdbcTemplate jdbc = ctx.jdbc();
            assertThat(indexDefinition(jdbc, "ix_eval_trials_active_status_created"))
                    .contains("(status, created_at, id)")
                    .contains("WHERE")
                    .contains("pending")
                    .contains("awaiting_grading");
            assertThat(indexDefinition(jdbc, "ix_run_tool_calls_active_status_run"))
                    .contains("(status, run_id)")
                    .contains("WHERE")
                    .contains("pending_approval")
                    .contains("approved")
                    .contains("executing");
        });
    }

    private static String indexDefinition(JdbcTemplate jdbc, String indexName) {
        return jdbc.queryForObject(
                "SELECT pg_get_indexdef(i.indexrelid) "
                        + "FROM pg_index i "
                        + "JOIN pg_class idx ON idx.oid = i.indexrelid "
                        + "JOIN pg_namespace n ON n.oid = idx.relnamespace "
                        + "WHERE n.nspname = current_schema() "
                        + "  AND idx.relname = ? "
                        + "  AND i.indisvalid",
                String.class,
                indexName);
    }
}
