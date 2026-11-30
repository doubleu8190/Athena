package com.athena.run.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import com.athena.run.entity.RunEventEntity;

@Mapper
public interface RunEventMapper extends BaseMapper<RunEventEntity> {

    /**
     * 按事件序号升序读取指定序号之后的事件页。
     */
    @Select(
            "SELECT * FROM run_events "
                    + "WHERE run_id = #{runId} AND session_id = #{sessionId} AND sequence > #{afterSequence} "
                    + "ORDER BY sequence ASC "
                    + "LIMIT #{limitPlusOne}")
    @ResultMap("mybatis-plus_RunEventEntity")
    List<RunEventEntity> listAfterSequence(
            @Param("runId") String runId,
            @Param("sessionId") String sessionId,
            @Param("afterSequence") long afterSequence,
            @Param("limitPlusOne") int limitPlusOne);
}
