package com.athena.maintenance.mapper;

import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface DatabaseMaintenanceMapper {

        @Delete("DELETE FROM auth_sessions "
                        + "WHERE id IN ("
                        + "    SELECT id FROM auth_sessions "
                        + "    WHERE expires_at < #{cutoff} "
                        + "    LIMIT #{limit}"
                        + ")")
        int deleteExpiredAuthSessionsByExpiry(@Param("cutoff") Instant cutoff, @Param("limit") int limit);

        @Delete("DELETE FROM auth_sessions "
                        + "WHERE id IN ("
                        + "    SELECT id FROM auth_sessions "
                        + "    WHERE revoked_at IS NOT NULL AND revoked_at < #{cutoff} "
                        + "    LIMIT #{limit}"
                        + ")")
        int deleteExpiredAuthSessionsByRevocation(@Param("cutoff") Instant cutoff, @Param("limit") int limit);

        default int deleteExpiredAuthSessions(Instant cutoff, int limit) {
                if (limit <= 0) {
                        return 0;
                }
                int deletedByExpiry = deleteExpiredAuthSessionsByExpiry(cutoff, limit);
                int remaining = limit - deletedByExpiry;
                if (remaining <= 0) {
                        return deletedByExpiry;
                }
                return deletedByExpiry + deleteExpiredAuthSessionsByRevocation(cutoff, remaining);
        }

        @Delete("DELETE FROM run_requests "
                        + "WHERE id IN ("
                        + "    SELECT id FROM run_requests "
                        + "    WHERE created_at < #{cutoff} "
                        + "    LIMIT #{limit}"
                        + ")")
        int deleteExpiredRunRequests(@Param("cutoff") Instant cutoff, @Param("limit") int limit);

        @Delete("DELETE FROM knowledge_requests "
                        + "WHERE ctid IN ("
                        + "    SELECT ctid FROM knowledge_requests "
                        + "    WHERE created_at < #{cutoff} "
                        + "    LIMIT #{limit}"
                        + ")")
        int deleteExpiredKnowledgeRequests(@Param("cutoff") Instant cutoff, @Param("limit") int limit);

        @Select("SELECT s.id FROM sessions s "
                        + "WHERE s.deleted_at IS NOT NULL "
                        + "  AND s.deleted_at < #{cutoff} "
                        + "  AND NOT EXISTS ("
                        + "      SELECT 1 FROM runs r "
                        + "      WHERE r.session_id = s.id "
                        + "        AND r.status IN ('queued', 'running', 'waiting_for_input', "
                        + "'waiting_for_approval', 'waiting_for_subagents', 'cancelling')"
                        + "  ) "
                        + "ORDER BY s.deleted_at ASC "
                        + "LIMIT #{limit}")
        List<String> selectExpiredSoftDeletedSessionIds(
                        @Param("cutoff") Instant cutoff, @Param("limit") int limit);

        @Select("SELECT s.id FROM sessions s "
                        + "WHERE s.origin = 'eval' "
                        + "  AND s.created_at < #{cutoff} "
                        + "  AND (s.eval_trial_id IS NULL OR NOT EXISTS ("
                        + "      SELECT 1 FROM eval_trials t WHERE t.id = s.eval_trial_id"
                        + "  )) "
                        + "  AND NOT EXISTS ("
                        + "      SELECT 1 FROM runs r "
                        + "      WHERE r.session_id = s.id "
                        + "        AND r.status IN ('queued', 'running', 'waiting_for_input', "
                        + "'waiting_for_approval', 'waiting_for_subagents', 'cancelling')"
                        + "  ) "
                        + "ORDER BY s.created_at ASC "
                        + "LIMIT #{limit}")
        List<String> selectOrphanedEvalSessionIds(
                        @Param("cutoff") Instant cutoff, @Param("limit") int limit);

        @Select("<script>"
                        + "SELECT DISTINCT object_key FROM session_files "
                        + "WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach> "
                        + "  AND object_key IS NOT NULL "
                        + "UNION "
                        + "SELECT DISTINCT extracted_text_object_key FROM session_files "
                        + "WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach> "
                        + "  AND extracted_text_object_key IS NOT NULL "
                        + "UNION "
                        + "SELECT DISTINCT log_object_key FROM skill_executions "
                        + "WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach> "
                        + "  AND log_object_key IS NOT NULL"
                        + "</script>")
        List<String> findMinioObjectKeysForSessions(@Param("sessionIds") List<String> sessionIds);

        enum SessionDeleteTarget {
                SKILL_EXECUTIONS("skill_executions", "session_id"),
                SESSION_FILES("session_files", "session_id"),
                RUN_INPUT_REQUESTS("run_input_requests", "session_id"),
                RUN_TOOL_CALLS("run_tool_calls", "session_id"),
                RUN_EVENTS("run_events", "session_id"),
                SESSION_CONTEXT_LEDGERS("session_context_ledgers", "session_id"),
                SESSION_CONTEXT_EPISODES("session_context_episodes", "session_id"),
                EXECUTION_MESSAGES("execution_messages", "session_id"),
                CONVERSATION_MESSAGES("conversation_messages", "session_id"),
                RUNS("runs", "session_id"),
                RUN_REQUESTS("run_requests", "session_id"),
                SESSIONS("sessions", "id");

                private final String tableName;
                private final String keyColumn;

                SessionDeleteTarget(String tableName, String keyColumn) {
                        this.tableName = tableName;
                        this.keyColumn = keyColumn;
                }

                public String getTableName() {
                        return tableName;
                }

                public String getKeyColumn() {
                        return keyColumn;
                }
        }

        enum RunChildDeleteTarget {
                RUN_REASONING_ROUNDS("run_reasoning_rounds"),
                RUN_SNAPSHOTS("run_snapshots");

                private final String tableName;

                RunChildDeleteTarget(String tableName) {
                        this.tableName = tableName;
                }

                public String getTableName() {
                        return tableName;
                }
        }

        enum SessionLinkClearTarget {
                PARENT_LEDGER_LINKS("session_context_ledgers", "parent_ledger_id = NULL"),
                FOLDED_EPISODE_LINKS("session_context_episodes", "folded_into_episode_id = NULL"),
                RUN_SELF_AND_REPORT_LINKS("runs", "retry_of_run_id = NULL, response_message_id = NULL"),
                CONVERSATION_REPLY_LINKS("conversation_messages", "reply_to_message_id = NULL");

                private final String tableName;
                private final String setClause;

                SessionLinkClearTarget(String tableName, String setClause) {
                        this.tableName = tableName;
                        this.setClause = setClause;
                }

                public String getTableName() {
                        return tableName;
                }

                public String getSetClause() {
                        return setClause;
                }
        }

        @Delete("<script>"
                        + "DELETE FROM ${target.tableName} WHERE ${target.keyColumn} IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int deleteBySessionIds(
                        @Param("target") SessionDeleteTarget target,
                        @Param("sessionIds") List<String> sessionIds);

        @Delete("<script>"
                        + "DELETE FROM ${target.tableName} WHERE run_id IN ("
                        + "SELECT id FROM runs WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + ")"
                        + "</script>")
        int deleteRunChildBySessionIds(
                        @Param("target") RunChildDeleteTarget target,
                        @Param("sessionIds") List<String> sessionIds);

        @Update("<script>"
                        + "UPDATE ${target.tableName} SET ${target.setClause} WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int clearLinksBySessionIds(
                        @Param("target") SessionLinkClearTarget target,
                        @Param("sessionIds") List<String> sessionIds);
}
