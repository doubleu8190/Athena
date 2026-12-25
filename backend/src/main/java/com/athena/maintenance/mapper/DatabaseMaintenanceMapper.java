package com.athena.maintenance.mapper;

import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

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
                        + "      SELECT 1 FROM graph_runs r "
                        + "      WHERE r.session_id = s.id "
                        + "        AND r.status IN ('QUEUED', 'RUNNING', 'WAITING_FOR_INTERACTION', 'CANCELLING')"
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
                        + "      SELECT 1 FROM graph_runs r "
                        + "      WHERE r.session_id = s.id "
                        + "        AND r.status IN ('QUEUED', 'RUNNING', 'WAITING_FOR_INTERACTION', 'CANCELLING')"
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
                        + "  AND log_object_key IS NOT NULL "
                        + "UNION "
                        + "SELECT DISTINCT ga.object_key FROM graph_artifacts ga "
                        + "JOIN threads t ON t.id = ga.thread_id "
                        + "WHERE t.session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach> "
                        + "  AND ga.object_key IS NOT NULL"
                        + "</script>")
        List<String> findMinioObjectKeysForSessions(@Param("sessionIds") List<String> sessionIds);

        enum SessionDeleteTarget {
                SKILL_EXECUTIONS("skill_executions", "session_id"),
                SESSION_FILES("session_files", "session_id"),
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

        @Delete("<script>"
                        + "DELETE FROM ${target.tableName} WHERE ${target.keyColumn} IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int deleteBySessionIds(
                        @Param("target") SessionDeleteTarget target,
                        @Param("sessionIds") List<String> sessionIds);
}
