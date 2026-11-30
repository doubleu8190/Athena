package com.athena.run.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.run.entity.SessionContextSummaryEntity;

@Mapper
public interface SessionContextSummaryMapper extends BaseMapper<SessionContextSummaryEntity> {

    @Select(
            "SELECT * FROM session_context_summaries "
                    + "WHERE session_id = #{sessionId} "
                    + "ORDER BY covered_through_sequence DESC, created_at DESC LIMIT 1")
    SessionContextSummaryEntity selectLatestBySessionId(@Param("sessionId") String sessionId);
}
