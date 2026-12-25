package com.athena.graph.projection;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ConversationMessageViewMapper extends BaseMapper<ConversationMessageViewEntity> {

    @Select("SELECT COALESCE(MAX(sequence), 0) FROM conversation_messages_view WHERE branch_id = #{branchId}")
    long selectMaxSequenceForBranch(@Param("branchId") String branchId);

    @Select("SELECT * FROM conversation_messages_view "
            + "WHERE thread_id = #{threadId} AND branch_id = #{branchId} "
            + "ORDER BY sequence ASC")
    @ResultMap("mybatis-plus_ConversationMessageViewEntity")
    List<ConversationMessageViewEntity> listByThreadAndBranch(
            @Param("threadId") String threadId,
            @Param("branchId") String branchId);

    @Select("<script>"
            + "SELECT * FROM conversation_messages_view "
            + "WHERE session_id = #{sessionId} AND branch_id = #{branchId} "
            + "<if test='beforeSequence != null'>AND sequence &lt; #{beforeSequence} </if>"
            + "ORDER BY sequence DESC "
            + "LIMIT #{limitPlusOne}"
            + "</script>")
    @ResultMap("mybatis-plus_ConversationMessageViewEntity")
    List<ConversationMessageViewEntity> listBySessionBranchDesc(
            @Param("sessionId") String sessionId,
            @Param("branchId") String branchId,
            @Param("beforeSequence") Long beforeSequence,
            @Param("limitPlusOne") int limitPlusOne);

    @Select("<script>"
            + "SELECT * FROM conversation_messages_view "
            + "WHERE session_id = #{sessionId} "
            + "<if test='branchId != null'>AND branch_id = #{branchId} </if>"
            + "<if test='fromSequence != null'>AND sequence &gt;= #{fromSequence} </if>"
            + "<if test='toSequence != null'>AND sequence &lt;= #{toSequence} </if>"
            + "ORDER BY sequence ASC "
            + "LIMIT #{limit}"
            + "</script>")
    @ResultMap("mybatis-plus_ConversationMessageViewEntity")
    List<ConversationMessageViewEntity> listBySessionBranchRange(
            @Param("sessionId") String sessionId,
            @Param("branchId") String branchId,
            @Param("fromSequence") Long fromSequence,
            @Param("toSequence") Long toSequence,
            @Param("limit") int limit);

    @Select("SELECT * FROM conversation_messages_view "
            + "WHERE session_id = #{sessionId} "
            + "ORDER BY sequence ASC")
    @ResultMap("mybatis-plus_ConversationMessageViewEntity")
    List<ConversationMessageViewEntity> listBySessionOrdered(@Param("sessionId") String sessionId);
}
