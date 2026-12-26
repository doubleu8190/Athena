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

    @Select("<script>"
            + "WITH RECURSIVE branch_chain AS ("
            + "    SELECT id, created_from_branch_id, fork_after_sequence, NULL::BIGINT AS max_seq, 0 AS depth "
            + "    FROM thread_branches "
            + "    WHERE id = #{branchId} AND thread_id = #{threadId} "
            + "    UNION ALL "
            + "    SELECT p.id, p.created_from_branch_id, p.fork_after_sequence, "
            + "           CASE WHEN c.max_seq IS NULL THEN c.fork_after_sequence "
            + "                WHEN c.fork_after_sequence IS NULL THEN c.max_seq "
            + "                ELSE LEAST(c.max_seq, c.fork_after_sequence) END AS max_seq, "
            + "           c.depth + 1 "
            + "    FROM thread_branches p "
            + "    JOIN branch_chain c ON p.id = c.created_from_branch_id"
            + ") "
            + "SELECT m.* "
            + "FROM conversation_messages_view m "
            + "JOIN branch_chain bc ON m.branch_id = bc.id "
            + "WHERE m.thread_id = #{threadId} "
            + "  AND (bc.max_seq IS NULL OR m.sequence &lt;= bc.max_seq) "
            + "<if test='beforeSequence != null'>AND m.sequence &lt; #{beforeSequence} </if>"
            + "ORDER BY m.sequence DESC, m.id DESC "
            + "LIMIT #{limitPlusOne}"
            + "</script>")
    @ResultMap("mybatis-plus_ConversationMessageViewEntity")
    List<ConversationMessageViewEntity> listAncestorChainMessagesDesc(
            @Param("threadId") String threadId,
            @Param("branchId") String branchId,
            @Param("beforeSequence") Long beforeSequence,
            @Param("limitPlusOne") int limitPlusOne);

    @Select("WITH RECURSIVE branch_chain AS ("
            + "    SELECT id, created_from_branch_id, fork_after_sequence, NULL::BIGINT AS max_seq, 0 AS depth "
            + "    FROM thread_branches "
            + "    WHERE id = #{branchId} AND thread_id = #{threadId} "
            + "    UNION ALL "
            + "    SELECT p.id, p.created_from_branch_id, p.fork_after_sequence, "
            + "           CASE WHEN c.max_seq IS NULL THEN c.fork_after_sequence "
            + "                WHEN c.fork_after_sequence IS NULL THEN c.max_seq "
            + "                ELSE LEAST(c.max_seq, c.fork_after_sequence) END AS max_seq, "
            + "           c.depth + 1 "
            + "    FROM thread_branches p "
            + "    JOIN branch_chain c ON p.id = c.created_from_branch_id"
            + ") "
            + "SELECT m.* "
            + "FROM conversation_messages_view m "
            + "JOIN branch_chain bc ON m.branch_id = bc.id "
            + "WHERE m.thread_id = #{threadId} "
            + "  AND (bc.max_seq IS NULL OR m.sequence <= bc.max_seq) "
            + "ORDER BY m.sequence ASC, m.id ASC")
    @ResultMap("mybatis-plus_ConversationMessageViewEntity")
    List<ConversationMessageViewEntity> listAncestorChainMessages(
            @Param("threadId") String threadId,
            @Param("branchId") String branchId);

    @Select("WITH RECURSIVE branch_chain AS ("
            + "    SELECT id, created_from_branch_id, fork_after_sequence, NULL::BIGINT AS max_seq, 0 AS depth "
            + "    FROM thread_branches "
            + "    WHERE id = #{branchId} AND thread_id = #{threadId} "
            + "    UNION ALL "
            + "    SELECT p.id, p.created_from_branch_id, p.fork_after_sequence, "
            + "           CASE WHEN c.max_seq IS NULL THEN c.fork_after_sequence "
            + "                WHEN c.fork_after_sequence IS NULL THEN c.max_seq "
            + "                ELSE LEAST(c.max_seq, c.fork_after_sequence) END AS max_seq, "
            + "           c.depth + 1 "
            + "    FROM thread_branches p "
            + "    JOIN branch_chain c ON p.id = c.created_from_branch_id"
            + ") "
            + "SELECT COALESCE(MAX(m.sequence), 0) "
            + "FROM conversation_messages_view m "
            + "JOIN branch_chain bc ON m.branch_id = bc.id "
            + "WHERE m.thread_id = #{threadId} "
            + "  AND (bc.max_seq IS NULL OR m.sequence <= bc.max_seq)")
    long selectMaxSequenceAlongAncestorChain(
            @Param("threadId") String threadId,
            @Param("branchId") String branchId);

    @Select("SELECT COALESCE(MAX(sequence), 0) FROM conversation_messages_view "
            + "WHERE thread_id = #{threadId} AND branch_id = #{branchId} AND checkpoint_id = #{checkpointId}")
    long selectMaxSequenceAtCheckpoint(
            @Param("threadId") String threadId,
            @Param("branchId") String branchId,
            @Param("checkpointId") String checkpointId);
}
