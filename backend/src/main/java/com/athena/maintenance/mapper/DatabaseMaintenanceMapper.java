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
                        + "       OR (revoked_at IS NOT NULL AND revoked_at < #{cutoff}) "
                        + "    LIMIT #{limit}"
                        + ")")
        int deleteExpiredAuthSessions(@Param("cutoff") Instant cutoff, @Param("limit") int limit);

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

        @Delete("<script>"
                        + "DELETE FROM skill_executions WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int deleteSkillExecutionsBySessionIds(@Param("sessionIds") List<String> sessionIds);

        @Delete("<script>"
                        + "DELETE FROM session_files WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int deleteSessionFilesBySessionIds(@Param("sessionIds") List<String> sessionIds);

        @Delete("<script>"
                        + "DELETE FROM run_input_requests WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int deleteRunInputRequestsBySessionIds(@Param("sessionIds") List<String> sessionIds);

        @Delete("<script>"
                        + "DELETE FROM run_tool_calls WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int deleteRunToolCallsBySessionIds(@Param("sessionIds") List<String> sessionIds);

        @Delete("<script>"
                        + "DELETE FROM run_events WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int deleteRunEventsBySessionIds(@Param("sessionIds") List<String> sessionIds);

        @Delete("<script>"
                        + "DELETE FROM run_reasoning_rounds WHERE run_id IN ("
                        + "SELECT id FROM runs WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + ")"
                        + "</script>")
        int deleteRunReasoningRoundsBySessionIds(@Param("sessionIds") List<String> sessionIds);

        @Update("<script>"
                        + "UPDATE session_context_ledgers SET parent_ledger_id = NULL WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int clearParentLedgerLinksBySessionIds(@Param("sessionIds") List<String> sessionIds);

        @Delete("<script>"
                        + "DELETE FROM session_context_ledgers WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int deleteContextLedgersBySessionIds(@Param("sessionIds") List<String> sessionIds);

        @Update("<script>"
                        + "UPDATE session_context_episodes SET folded_into_episode_id = NULL WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int clearFoldedEpisodeLinksBySessionIds(@Param("sessionIds") List<String> sessionIds);

        @Delete("<script>"
                        + "DELETE FROM session_context_episodes WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int deleteContextEpisodesBySessionIds(@Param("sessionIds") List<String> sessionIds);

        @Update("<script>"
                        + "UPDATE runs SET retry_of_run_id = NULL, response_message_id = NULL WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int clearRunSelfAndReportLinksBySessionIds(@Param("sessionIds") List<String> sessionIds);

        @Delete("<script>"
                        + "DELETE FROM execution_messages WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int deleteExecutionMessagesBySessionIds(@Param("sessionIds") List<String> sessionIds);

        @Update("<script>"
                        + "UPDATE conversation_messages SET reply_to_message_id = NULL WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int clearConversationReplyLinksBySessionIds(@Param("sessionIds") List<String> sessionIds);

        @Delete("<script>"
                        + "DELETE FROM conversation_messages WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int deleteConversationMessagesBySessionIds(@Param("sessionIds") List<String> sessionIds);

        @Delete("<script>"
                        + "DELETE FROM run_snapshots WHERE run_id IN ("
                        + "SELECT id FROM runs WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + ")"
                        + "</script>")
        int deleteRunSnapshotsBySessionIds(@Param("sessionIds") List<String> sessionIds);

        @Delete("<script>"
                        + "DELETE FROM runs WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int deleteRunsBySessionIds(@Param("sessionIds") List<String> sessionIds);

        @Delete("<script>"
                        + "DELETE FROM run_requests WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int deleteRunRequestsBySessionIds(@Param("sessionIds") List<String> sessionIds);

        @Delete("<script>"
                        + "DELETE FROM sessions WHERE id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
                        + "</script>")
        int deleteSessionsByIds(@Param("sessionIds") List<String> sessionIds);
}
