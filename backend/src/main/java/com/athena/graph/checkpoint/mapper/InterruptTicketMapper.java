package com.athena.graph.checkpoint.mapper;

import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface InterruptTicketMapper extends BaseMapper<InterruptTicketEntity> {

        @Select("SELECT * FROM interrupt_tickets "
                        + "WHERE run_id = #{runId} "
                        + "ORDER BY created_at ASC, id ASC")
        @ResultMap("mybatis-plus_InterruptTicketEntity")
        List<InterruptTicketEntity> selectByRunId(@Param("runId") String runId);

        @Select("SELECT * FROM interrupt_tickets "
                        + "WHERE run_id = #{runId} AND status = 'PENDING' "
                        + "ORDER BY created_at ASC, id ASC")
        @ResultMap("mybatis-plus_InterruptTicketEntity")
        List<InterruptTicketEntity> selectPendingByRunId(@Param("runId") String runId);

        @Select("SELECT * FROM interrupt_tickets "
                        + "WHERE run_id = #{runId} AND status = 'PENDING' "
                        + "ORDER BY created_at ASC, id ASC FOR UPDATE")
        @ResultMap("mybatis-plus_InterruptTicketEntity")
        List<InterruptTicketEntity> selectPendingByRunIdForUpdate(@Param("runId") String runId);

        @Select("SELECT * FROM interrupt_tickets "
                        + "WHERE thread_id = #{threadId} AND status = 'PENDING' "
                        + "ORDER BY created_at ASC, id ASC")
        @ResultMap("mybatis-plus_InterruptTicketEntity")
        List<InterruptTicketEntity> selectPendingByThreadId(@Param("threadId") String threadId);

        @Select("SELECT * FROM interrupt_tickets "
                        + "WHERE status = 'PENDING' "
                        + "AND (assigned_actor_ids @> ARRAY[#{actorId}]::text[] "
                        + "     OR assigned_role_ids @> ARRAY[#{roleId}]::text[]) "
                        + "ORDER BY created_at ASC, id ASC")
        @ResultMap("mybatis-plus_InterruptTicketEntity")
        List<InterruptTicketEntity> selectPendingByActorOrRole(
                        @Param("actorId") String actorId,
                        @Param("roleId") String roleId);

        @Update("UPDATE interrupt_tickets SET "
                        + "status = #{status}, "
                        + "resolved_by = #{resolvedBy}, "
                        + "decision = #{decision,typeHandler=com.athena.config.typehandler.JsonbMapTypeHandler}, "
                        + "resolved_at = #{resolvedAt} "
                        + "WHERE id = #{ticketId} AND status = 'PENDING'")
        int resolveTicket(
                        @Param("ticketId") String ticketId,
                        @Param("status") String status,
                        @Param("resolvedBy") String resolvedBy,
                        @Param("decision") Map<String, Object> decision,
                        @Param("resolvedAt") Instant resolvedAt);

        @Update("UPDATE interrupt_tickets SET status = 'CANCELLED', resolved_at = #{now} "
                        + "WHERE run_id = #{runId} AND status = 'PENDING'")
        int cancelPendingByRunId(@Param("runId") String runId, @Param("now") Instant now);
}
