package com.athena.graph.checkpoint.mapper;

import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ThreadMapper extends BaseMapper<ThreadEntity> {

    @Select("SELECT * FROM threads WHERE session_id = #{sessionId} LIMIT 1")
    ThreadEntity selectBySessionId(@Param("sessionId") String sessionId);

    @Select("SELECT * FROM threads WHERE session_id = #{sessionId} FOR UPDATE")
    ThreadEntity selectBySessionIdForUpdate(@Param("sessionId") String sessionId);

    @Select("SELECT * FROM threads WHERE id = #{threadId} FOR UPDATE")
    ThreadEntity selectByIdForUpdate(@Param("threadId") String threadId);

    @Update("UPDATE threads SET active_branch_id = #{branchId}, updated_at = clock_timestamp() "
            + "WHERE id = #{threadId}")
    int updateActiveBranch(@Param("threadId") String threadId, @Param("branchId") String branchId);
}
