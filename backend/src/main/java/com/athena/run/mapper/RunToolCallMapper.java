package com.athena.run.mapper;

import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunToolCallStatus;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface RunToolCallMapper extends BaseMapper<RunToolCallEntity> {

        @Select("SELECT * FROM run_tool_calls "
                        + "WHERE run_id = #{runId} AND session_id = #{sessionId} AND ordinal > #{afterOrdinal} "
                        + "ORDER BY ordinal ASC "
                        + "LIMIT #{limitPlusOne}")
        @ResultMap("mybatis-plus_RunToolCallEntity")
        List<RunToolCallEntity> listAfterOrdinal(
                        @Param("runId") String runId,
                        @Param("sessionId") String sessionId,
                        @Param("afterOrdinal") long afterOrdinal,
                        @Param("limitPlusOne") int limitPlusOne);

        @Select("SELECT * FROM run_tool_calls "
                        + "WHERE run_id = #{runId} AND session_id = #{sessionId} "
                        + "AND (id = #{callId} OR protocol_tool_call_id = #{callId})")
        @ResultMap("mybatis-plus_RunToolCallEntity")
        RunToolCallEntity selectByRunAndCallId(
                        @Param("runId") String runId,
                        @Param("sessionId") String sessionId,
                        @Param("callId") String callId);

        @Select("SELECT * FROM run_tool_calls "
                        + "WHERE run_id = #{runId} AND session_id = #{sessionId} "
                        + "AND (id = #{callId} OR protocol_tool_call_id = #{callId}) "
                        + "FOR UPDATE")
        @ResultMap("mybatis-plus_RunToolCallEntity")
        RunToolCallEntity selectByRunAndCallIdForUpdate(
                        @Param("runId") String runId,
                        @Param("sessionId") String sessionId,
                        @Param("callId") String callId);

        @Select("SELECT * FROM run_tool_calls "
                        + "WHERE run_id = #{runId} AND status = 'pending_approval' "
                        + "ORDER BY ordinal ASC")
        @ResultMap("mybatis-plus_RunToolCallEntity")
        List<RunToolCallEntity> selectPendingApprovals(@Param("runId") String runId);

        @Select("SELECT * FROM run_tool_calls "
                        + "WHERE run_id = #{runId} AND session_id = #{sessionId} AND status = 'pending_approval' "
                        + "ORDER BY ordinal ASC FOR UPDATE")
        @ResultMap("mybatis-plus_RunToolCallEntity")
        List<RunToolCallEntity> selectPendingApprovalsForUpdate(
                        @Param("runId") String runId, @Param("sessionId") String sessionId);

        @Select("SELECT COUNT(*) FROM run_tool_calls "
                        + "WHERE run_id = #{runId} AND status = 'unknown'")
        long countUnknownCalls(@Param("runId") String runId);

        @Select("SELECT * FROM run_tool_calls "
                        + "WHERE run_id = #{runId} AND status = 'approved' "
                        + "ORDER BY ordinal ASC")
        @ResultMap("mybatis-plus_RunToolCallEntity")
        List<RunToolCallEntity> selectApprovedCalls(@Param("runId") String runId);

        @Select("<script>"
                        + "SELECT * FROM run_tool_calls "
                        + "WHERE run_id IN "
                        + "<foreach collection='runIds' item='runId' open='(' separator=',' close=')'>#{runId}</foreach> "
                        + "ORDER BY ordinal ASC"
                        + "</script>")
        @ResultMap("mybatis-plus_RunToolCallEntity")
        List<RunToolCallEntity> listByRunIds(@Param("runIds") Collection<String> runIds);

        @Select("SELECT COALESCE(MAX(ordinal), 0) FROM run_tool_calls WHERE run_id = #{runId}")
        long selectMaxOrdinal(@Param("runId") String runId);

        @Update("UPDATE run_tool_calls SET status = 'unknown', finished_at = #{now}, "
                        + "error_code = 'tool_execution_interrupted', "
                        + "outcome = jsonb_build_object('status', 'unknown', 'summary', '工具执行中断，结果未知。', 'truncated', false) "
                        + "WHERE run_id = #{runId} AND status = 'executing' "
                        + "AND function_name <> 'dispatch_subagents' "
                        + "AND tool_id IS DISTINCT FROM 'builtin_dispatch_subagents' "
                        + "AND function_name <> 'request_user_input' "
                        + "AND tool_id IS DISTINCT FROM 'builtin_request_user_input'")
        int markExecutingRegularCallsUnknown(
                        @Param("runId") String runId, @Param("now") Instant now);

        /**
         * 查询处于 executing 状态的委派子智能体工具调用。
         */
        @Select("SELECT * FROM run_tool_calls "
                        + "WHERE run_id = #{runId} AND status = 'executing' "
                        + "AND (function_name = 'dispatch_subagents' OR tool_id = 'builtin_dispatch_subagents') "
                        + "ORDER BY ordinal ASC")
        @ResultMap("mybatis-plus_RunToolCallEntity")
        List<RunToolCallEntity> selectExecutingDispatchCalls(@Param("runId") String runId);

        /**
         * 查询处于 executing 状态的澄清提问工具调用。
         */
        @Select("SELECT * FROM run_tool_calls "
                        + "WHERE run_id = #{runId} AND status = 'executing' "
                        + "AND (function_name = 'request_user_input' OR tool_id = 'builtin_request_user_input') "
                        + "ORDER BY ordinal ASC")
        @ResultMap("mybatis-plus_RunToolCallEntity")
        List<RunToolCallEntity> selectExecutingUserInputCalls(@Param("runId") String runId);

        /**
         * 查询已拒绝/取消但尚未写入 tool 执行轨迹结果的工具调用（用于审批拒绝恢复时补齐工具回执）。
         */
        @Select("SELECT * FROM run_tool_calls "
                        + "WHERE run_id = #{runId} AND status = 'cancelled' AND result_message_id IS NULL "
                        + "ORDER BY ordinal ASC")
        @ResultMap("mybatis-plus_RunToolCallEntity")
        List<RunToolCallEntity> selectCancelledCallsWithoutResult(@Param("runId") String runId);

        @Select("<script>"
                        + "SELECT * FROM run_tool_calls "
                        + "WHERE session_id = #{sessionId} "
                        + "AND btrim(function_name) NOT IN "
                        + "<foreach collection='excludedIdentifiers' item='identifier'"
                        + " open='(' separator=',' close=')'>#{identifier}</foreach> "
                        + "AND (tool_id IS NULL OR btrim(tool_id) NOT IN "
                        + "<foreach collection='excludedIdentifiers' item='identifier'"
                        + " open='(' separator=',' close=')'>#{identifier}</foreach>) "
                        + "<if test='cursorOrdinal != null'>"
                        + "<choose>"
                        + "<when test='cursorApprovalRequestedAt == null'>"
                        + "AND (approval_requested_at IS NOT NULL "
                        + "OR (approval_requested_at IS NULL AND "
                        + "(ordinal &lt; #{cursorOrdinal} "
                        + "OR (ordinal = #{cursorOrdinal} AND id &lt; #{cursorId})))) "
                        + "</when>"
                        + "<otherwise>"
                        + "AND approval_requested_at IS NOT NULL AND "
                        + "(approval_requested_at &lt; #{cursorApprovalRequestedAt} "
                        + "OR (approval_requested_at = #{cursorApprovalRequestedAt} AND "
                        + "(ordinal &lt; #{cursorOrdinal} "
                        + "OR (ordinal = #{cursorOrdinal} AND id &lt; #{cursorId})))) "
                        + "</otherwise>"
                        + "</choose>"
                        + "</if>"
                        + "ORDER BY approval_requested_at DESC NULLS FIRST, ordinal DESC, id DESC "
                        + "LIMIT #{limit}"
                        + "</script>")
        @ResultMap("mybatis-plus_RunToolCallEntity")
        List<RunToolCallEntity> listSessionCallsForRecall(
                        @Param("sessionId") String sessionId,
                        @Param("excludedIdentifiers") Collection<String> excludedIdentifiers,
                        @Param("cursorApprovalRequestedAt") Instant cursorApprovalRequestedAt,
                        @Param("cursorOrdinal") Long cursorOrdinal,
                        @Param("cursorId") String cursorId,
                        @Param("limit") int limit);

        @Select("<script>"
                        + "SELECT COUNT(*) FROM run_tool_calls "
                        + "WHERE session_id = #{sessionId} "
                        + "AND btrim(function_name) NOT IN "
                        + "<foreach collection='excludedIdentifiers' item='identifier'"
                        + " open='(' separator=',' close=')'>#{identifier}</foreach> "
                        + "AND (tool_id IS NULL OR btrim(tool_id) NOT IN "
                        + "<foreach collection='excludedIdentifiers' item='identifier'"
                        + " open='(' separator=',' close=')'>#{identifier}</foreach>)"
                        + "</script>")
        long countSessionCallsForRecall(
                        @Param("sessionId") String sessionId,
                        @Param("excludedIdentifiers") Collection<String> excludedIdentifiers);

        default void cancelToolCalls(
                        List<RunToolCallEntity> calls, Instant now, String errorCode, String summary) {
                if (calls == null || calls.isEmpty()) {
                        return;
                }
                Map<String, Object> outcome = Map.of(
                                "status", "cancelled",
                                "summary", summary,
                                "truncated", false);
                for (RunToolCallEntity call : calls) {
                        call.setStatus(RunToolCallStatus.CANCELLED);
                        call.setFinishedAt(now);
                        call.setErrorCode(errorCode);
                        call.setOutcome(outcome);
                        updateById(call);
                }
        }
}
