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

        @Select("SELECT COUNT(*) FROM interrupt_tickets it "
                        + "JOIN graph_runs gr ON gr.id = it.run_id "
                        + "WHERE gr.branch_id = #{branchId} AND it.status = 'PENDING'")
        int countPendingByBranchId(@Param("branchId") String branchId);

        @Select("SELECT * FROM interrupt_tickets WHERE id = #{ticketId} FOR UPDATE")
        @ResultMap("mybatis-plus_InterruptTicketEntity")
        InterruptTicketEntity selectByIdForUpdate(@Param("ticketId") String ticketId);

        @Select("SELECT * FROM interrupt_tickets "
                        + "WHERE status = 'PENDING' "
                        + "AND (assigned_actor_ids @> ARRAY[#{actorId}]::text[] "
                        + "     OR assigned_role_ids @> ARRAY[#{roleId}]::text[]) "
                        + "ORDER BY created_at ASC, id ASC")
        @ResultMap("mybatis-plus_InterruptTicketEntity")
        List<InterruptTicketEntity> selectPendingByActorOrRole(
                        @Param("actorId") String actorId,
                        @Param("roleId") String roleId);

        @Select("<script>"
                        + "SELECT * FROM interrupt_tickets "
                        + "WHERE 1 = 1 "
                        + "<if test='tab == \"pending\"'>"
                        + "  AND status = 'PENDING' "
                        + "  AND (assigned_actor_ids @&gt; ARRAY[#{actorId}]::text[] "
                        + "       OR assigned_role_ids @&gt; ARRAY[#{roleId}]::text[]) "
                        + "</if>"
                        + "<if test='tab == \"initiated\"'>"
                        + "  AND initiator_id = #{actorId} "
                        + "</if>"
                        + "<if test='tab == \"resolved\"'>"
                        + "  AND status &lt;&gt; 'PENDING' "
                        + "  AND (resolved_by = #{actorId} "
                        + "       OR assigned_actor_ids @&gt; ARRAY[#{actorId}]::text[] "
                        + "       OR assigned_role_ids @&gt; ARRAY[#{roleId}]::text[] "
                        + "       OR initiator_id = #{actorId}) "
                        + "</if>"
                        + "<if test='status != null and status != \"\"'>AND status = #{status} </if>"
                        + "<if test='interruptType != null and interruptType != \"\"'>AND interrupt_type = #{interruptType} </if>"
                        + "ORDER BY created_at DESC, id DESC "
                        + "LIMIT #{limit}"
                        + "</script>")
        @ResultMap("mybatis-plus_InterruptTicketEntity")
        List<InterruptTicketEntity> selectInbox(
                        @Param("actorId") String actorId,
                        @Param("roleId") String roleId,
                        @Param("tab") String tab,
                        @Param("status") String status,
                        @Param("interruptType") String interruptType,
                        @Param("limit") int limit);

        @Select("SELECT COUNT(*) FROM interrupt_tickets "
                        + "WHERE status = 'PENDING' "
                        + "AND (assigned_actor_ids @> ARRAY[#{actorId}]::text[] "
                        + "     OR assigned_role_ids @> ARRAY[#{roleId}]::text[])")
        long countPendingByActorOrRole(
                        @Param("actorId") String actorId,
                        @Param("roleId") String roleId);

        @Select("SELECT * FROM interrupt_tickets "
                        + "WHERE status = 'PENDING' AND expires_at IS NOT NULL AND expires_at <= #{now} "
                        + "ORDER BY expires_at ASC, id ASC "
                        + "FOR UPDATE SKIP LOCKED "
                        + "LIMIT #{limit}")
        @ResultMap("mybatis-plus_InterruptTicketEntity")
        List<InterruptTicketEntity> selectExpiredPendingForUpdateSkipLocked(
                        @Param("now") Instant now,
                        @Param("limit") int limit);

        @Update("UPDATE interrupt_tickets SET "
                        + "assigned_actor_ids = #{assignedActorIds,typeHandler=com.athena.config.typehandler.StringArrayTypeHandler}, "
                        + "assigned_role_ids = #{assignedRoleIds,typeHandler=com.athena.config.typehandler.StringArrayTypeHandler}, "
                        + "required_actor_ids = #{requiredActorIds,typeHandler=com.athena.config.typehandler.StringArrayTypeHandler}, "
                        + "expires_at = #{expiresAt}, "
                        + "summary_for_initiator = #{summaryForInitiator}, "
                        + "updated_at = #{now} "
                        + "WHERE id = #{ticketId} AND status = 'PENDING'")
        int updateRoutingAndExpiry(
                        @Param("ticketId") String ticketId,
                        @Param("assignedActorIds") List<String> assignedActorIds,
                        @Param("assignedRoleIds") List<String> assignedRoleIds,
                        @Param("requiredActorIds") List<String> requiredActorIds,
                        @Param("expiresAt") Instant expiresAt,
                        @Param("summaryForInitiator") String summaryForInitiator,
                        @Param("now") Instant now);

        @Update("UPDATE interrupt_tickets SET "
                        + "status = #{status}, "
                        + "resolved_by = #{resolvedBy}, "
                        + "decision = #{decision,typeHandler=com.athena.config.typehandler.JsonbMapTypeHandler}, "
                        + "resolved_at = #{resolvedAt}, "
                        + "updated_at = #{resolvedAt} "
                        + "WHERE id = #{ticketId} AND status = 'PENDING'")
        int resolveTicket(
                        @Param("ticketId") String ticketId,
                        @Param("status") String status,
                        @Param("resolvedBy") String resolvedBy,
                        @Param("decision") Map<String, Object> decision,
                        @Param("resolvedAt") Instant resolvedAt);

        @Update("UPDATE interrupt_tickets SET status = 'CANCELLED', resolved_at = #{now}, updated_at = #{now} "
                        + "WHERE run_id = #{runId} AND status = 'PENDING'")
        int cancelPendingByRunId(@Param("runId") String runId, @Param("now") Instant now);
}
