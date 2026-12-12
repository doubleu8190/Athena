package com.athena.run.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import com.athena.run.entity.RunToolCallEntity;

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

        @Select("SELECT COUNT(*) FROM run_tool_calls "
                        + "WHERE run_id = #{runId} AND status = 'unknown'")
        long countUnknownCalls(@Param("runId") String runId);

        @Select("SELECT * FROM run_tool_calls "
                        + "WHERE run_id = #{runId} AND status = 'approved' "
                        + "ORDER BY ordinal ASC")
        @ResultMap("mybatis-plus_RunToolCallEntity")
        List<RunToolCallEntity> selectApprovedCalls(@Param("runId") String runId);

        @Select("SELECT protocol_tool_call_id FROM run_tool_calls WHERE run_id = #{runId}")
    List<String> listProtocolToolCallIds(@Param("runId") String runId);

    @Select("SELECT COALESCE(MAX(ordinal), 0) FROM run_tool_calls WHERE run_id = #{runId}")
        long selectMaxOrdinal(@Param("runId") String runId);

        @Select("SELECT * FROM run_tool_calls "
                        + "WHERE run_id = #{runId} AND status = 'executing' AND execution_epoch < #{epoch} "
                        + "AND function_name <> 'dispatch_subagents' "
                        + "AND tool_id IS DISTINCT FROM 'builtin_dispatch_subagents' "
                        + "ORDER BY ordinal ASC FOR UPDATE")
        @ResultMap("mybatis-plus_RunToolCallEntity")
        List<RunToolCallEntity> selectInterruptedToolsForUpdate(
                        @Param("runId") String runId, @Param("epoch") long epoch);

        @Update("UPDATE run_tool_calls SET status = 'unknown', finished_at = #{now}, "
                        + "error_code = 'tool_execution_interrupted', "
                        + "outcome = jsonb_build_object('status', 'unknown', 'summary', '工具执行中断，结果未知。', 'truncated', false) "
                        + "WHERE run_id = #{runId} AND status = 'executing' "
                        + "AND function_name <> 'dispatch_subagents' "
                        + "AND tool_id IS DISTINCT FROM 'builtin_dispatch_subagents'")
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
         * 查询已拒绝/取消但尚未写入 tool 执行轨迹结果的工具调用（用于审批拒绝恢复时补齐工具回执）。
         */
        @Select("SELECT * FROM run_tool_calls "
                        + "WHERE run_id = #{runId} AND status = 'cancelled' AND result_message_id IS NULL "
                        + "ORDER BY ordinal ASC")
        @ResultMap("mybatis-plus_RunToolCallEntity")
        List<RunToolCallEntity> selectCancelledCallsWithoutResult(@Param("runId") String runId);
}
