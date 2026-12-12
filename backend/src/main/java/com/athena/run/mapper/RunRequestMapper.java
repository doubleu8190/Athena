package com.athena.run.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import com.athena.run.entity.RunRequestEntity;

@Mapper
public interface RunRequestMapper extends BaseMapper<RunRequestEntity> {

    @Select(
            "SELECT * FROM run_requests "
                    + "WHERE owner_id = #{ownerId} AND session_id = #{sessionId} "
                    + "AND operation = #{operation} AND idempotency_key = #{idempotencyKey}")
    @ResultMap("mybatis-plus_RunRequestEntity")
    RunRequestEntity selectByScopeKey(
            @Param("ownerId") String ownerId,
            @Param("sessionId") String sessionId,
            @Param("operation") String operation,
            @Param("idempotencyKey") String idempotencyKey);
}
