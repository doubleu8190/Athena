package com.athena.graph.checkpoint.mapper;

import com.athena.graph.checkpoint.entity.InterruptTicketActionEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface InterruptTicketActionMapper extends BaseMapper<InterruptTicketActionEntity> {

    @Select("SELECT * FROM interrupt_ticket_actions "
            + "WHERE ticket_id = #{ticketId} "
            + "ORDER BY created_at ASC, id ASC")
    @ResultMap("mybatis-plus_InterruptTicketActionEntity")
    List<InterruptTicketActionEntity> listByTicketId(@Param("ticketId") String ticketId);

    @Select("SELECT DISTINCT actor_id FROM interrupt_ticket_actions "
            + "WHERE ticket_id = #{ticketId} "
            + "AND action_type IN ('APPROVE', 'EDIT_APPROVE')")
    List<String> listApprovedActorIdsByTicketId(@Param("ticketId") String ticketId);
}
