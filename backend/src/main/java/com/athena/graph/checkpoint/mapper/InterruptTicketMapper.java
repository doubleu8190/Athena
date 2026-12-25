package com.athena.graph.checkpoint.mapper;

import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface InterruptTicketMapper extends BaseMapper<InterruptTicketEntity> {

        @Select("SELECT * FROM interrupt_tickets "
                        + "WHERE run_id = #{runId} AND status = 'PENDING' "
                        + "ORDER BY created_at ASC, id ASC")
        @ResultMap("mybatis-plus_InterruptTicketEntity")
        List<InterruptTicketEntity> selectPendingByRunId(@Param("runId") String runId);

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
}
