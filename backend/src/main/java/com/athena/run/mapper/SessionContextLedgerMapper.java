package com.athena.run.mapper;

import com.athena.run.entity.SessionContextLedgerEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface SessionContextLedgerMapper extends BaseMapper<SessionContextLedgerEntity> {

    @ResultMap("mybatis-plus_SessionContextLedgerEntity")
    @Select("SELECT * FROM session_context_ledgers "
            + "WHERE session_id = #{sessionId} "
            + "ORDER BY covered_through_sequence DESC, created_at DESC LIMIT 1")
    SessionContextLedgerEntity selectLatestBySessionId(@Param("sessionId") String sessionId);
}
