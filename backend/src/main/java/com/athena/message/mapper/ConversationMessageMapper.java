package com.athena.message.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import com.athena.message.entity.ConversationMessageEntity;

@Mapper
public interface ConversationMessageMapper extends BaseMapper<ConversationMessageEntity> {

    /**
     * 仅查询主 Run（depth = 0）产生的正式对话消息，隔离内部子代理交互。
     */
    @Select(
            "<script>"
                    + "SELECT cm.*, cm.role = 'assistant' AND r.status = 'completed' "
                    + "AND r.response_message_id = cm.id AND EXISTS (SELECT 1 FROM run_reasoning_rounds rr WHERE rr.run_id = cm.run_id) AS has_reasoning "
                    + "FROM conversation_messages cm "
                    + "INNER JOIN runs r ON r.id = cm.run_id "
                    + "WHERE cm.session_id = #{sessionId} "
                    + "AND r.depth = 0 "
                    + "<if test='beforeSequence != null'>"
                    + "AND cm.sequence &lt; #{beforeSequence} "
                    + "</if>"
                    + "ORDER BY cm.sequence DESC "
                    + "LIMIT #{limitPlusOne}"
                    + "</script>")
    @ResultMap("mybatis-plus_ConversationMessageEntity")
    List<ConversationMessageEntity> listMainRunMessages(
            @Param("sessionId") String sessionId,
            @Param("beforeSequence") Long beforeSequence,
            @Param("limitPlusOne") int limitPlusOne);
}
