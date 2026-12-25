package com.athena.graph.projection;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ToolCallAuditMapper extends BaseMapper<ToolCallAuditEntity> {

    @Select("SELECT * FROM tool_call_audit WHERE run_id = #{runId} ORDER BY ordinal ASC, created_at ASC, id ASC")
    @ResultMap("mybatis-plus_ToolCallAuditEntity")
    List<ToolCallAuditEntity> listByRunId(@Param("runId") String runId);

    @Select("SELECT * FROM tool_call_audit "
            + "WHERE thread_id = #{threadId} AND tool_id = #{toolId} "
            + "ORDER BY created_at DESC, id DESC")
    @ResultMap("mybatis-plus_ToolCallAuditEntity")
    List<ToolCallAuditEntity> listByThreadAndTool(
            @Param("threadId") String threadId,
            @Param("toolId") String toolId);

    @Select("SELECT * FROM tool_call_audit "
            + "WHERE run_id = #{runId} AND ordinal > #{afterOrdinal} "
            + "ORDER BY ordinal ASC, created_at ASC, id ASC "
            + "LIMIT #{limitPlusOne}")
    @ResultMap("mybatis-plus_ToolCallAuditEntity")
    List<ToolCallAuditEntity> listByRunAfterOrdinal(
            @Param("runId") String runId,
            @Param("afterOrdinal") long afterOrdinal,
            @Param("limitPlusOne") int limitPlusOne);

    @Select("SELECT * FROM tool_call_audit "
            + "WHERE run_id = #{runId} AND (protocol_tool_call_id = #{callId} OR id = #{callId}) "
            + "LIMIT 1")
    @ResultMap("mybatis-plus_ToolCallAuditEntity")
    ToolCallAuditEntity selectByRunAndCallId(
            @Param("runId") String runId,
            @Param("callId") String callId);

    @Select("SELECT * FROM tool_call_audit "
            + "WHERE session_id = #{sessionId} AND (protocol_tool_call_id = #{callId} OR id = #{callId}) "
            + "ORDER BY created_at DESC LIMIT 1")
    @ResultMap("mybatis-plus_ToolCallAuditEntity")
    ToolCallAuditEntity selectBySessionAndCallId(
            @Param("sessionId") String sessionId,
            @Param("callId") String callId);

    @Select("SELECT * FROM tool_call_audit "
            + "WHERE session_id = #{sessionId} "
            + "ORDER BY created_at ASC, ordinal ASC, id ASC")
    @ResultMap("mybatis-plus_ToolCallAuditEntity")
    List<ToolCallAuditEntity> listBySessionOrdered(@Param("sessionId") String sessionId);

    @Insert("INSERT INTO tool_call_audit ("
            + "id, thread_id, branch_id, run_id, session_id, checkpoint_ns, checkpoint_id, "
            + "tool_id, protocol_tool_call_id, function_name, tool_kind, ordinal, "
            + "proposed_arguments, approved_arguments, approved_by, approved_at, ticket_id, "
            + "result_artifact_id, summary_text, output_text, status, duration_ms, error_code, created_at"
            + ") VALUES ("
            + "#{id}, #{threadId}, #{branchId}, #{runId}, #{sessionId}, #{checkpointNs}, #{checkpointId}, "
            + "#{toolId}, #{protocolToolCallId}, #{functionName}, #{toolKind}, #{ordinal}, "
            + "#{proposedArguments,typeHandler=com.athena.config.typehandler.JsonbMapTypeHandler}, "
            + "#{approvedArguments,typeHandler=com.athena.config.typehandler.JsonbMapTypeHandler}, "
            + "#{approvedBy}, #{approvedAt}, #{ticketId}, "
            + "#{resultArtifactId}, #{summaryText}, #{outputText}, #{status}, #{durationMs}, #{errorCode}, #{createdAt}"
            + ") ON CONFLICT (run_id, checkpoint_ns, protocol_tool_call_id) "
            + "WHERE protocol_tool_call_id IS NOT NULL "
            + "DO UPDATE SET "
            + "checkpoint_id = EXCLUDED.checkpoint_id, "
            + "approved_arguments = COALESCE(EXCLUDED.approved_arguments, tool_call_audit.approved_arguments), "
            + "approved_by = COALESCE(EXCLUDED.approved_by, tool_call_audit.approved_by), "
            + "approved_at = COALESCE(EXCLUDED.approved_at, tool_call_audit.approved_at), "
            + "ticket_id = COALESCE(EXCLUDED.ticket_id, tool_call_audit.ticket_id), "
            + "result_artifact_id = COALESCE(EXCLUDED.result_artifact_id, tool_call_audit.result_artifact_id), "
            + "summary_text = COALESCE(EXCLUDED.summary_text, tool_call_audit.summary_text), "
            + "output_text = COALESCE(EXCLUDED.output_text, tool_call_audit.output_text), "
            + "status = EXCLUDED.status, "
            + "duration_ms = COALESCE(EXCLUDED.duration_ms, tool_call_audit.duration_ms), "
            + "error_code = EXCLUDED.error_code")
    int upsertAudit(ToolCallAuditEntity entity);
}
