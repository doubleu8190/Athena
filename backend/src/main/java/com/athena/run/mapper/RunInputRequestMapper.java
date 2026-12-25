package com.athena.run.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import com.athena.run.entity.RunInputRequestEntity;

@Mapper
public interface RunInputRequestMapper extends BaseMapper<RunInputRequestEntity> {

        @Select("SELECT * FROM run_input_requests "
                        + "WHERE run_id = #{runId} AND status = 'pending' "
                        + "LIMIT 1")
        @ResultMap("mybatis-plus_RunInputRequestEntity")
        RunInputRequestEntity selectPendingByRunId(@Param("runId") String runId);

        @Update("UPDATE run_input_requests SET status = 'closed', closed_at = #{now} "
                        + "WHERE run_id = #{runId} AND status = 'pending'")
        int closePendingByRunId(@Param("runId") String runId, @Param("now") Instant now);

        @Select("SELECT * FROM run_input_requests "
                        + "WHERE id = #{id} AND run_id = #{runId} AND session_id = #{sessionId} "
                        + "FOR UPDATE")
        @ResultMap("mybatis-plus_RunInputRequestEntity")
        RunInputRequestEntity selectByIdAndRunForUpdate(
                        @Param("id") String id,
                        @Param("runId") String runId,
                        @Param("sessionId") String sessionId);

        @Select("SELECT * FROM run_input_requests "
                        + "WHERE run_id = #{runId} AND status = 'pending' "
                        + "ORDER BY created_at ASC, id ASC")
        @ResultMap("mybatis-plus_RunInputRequestEntity")
        List<RunInputRequestEntity> listPendingByRunId(@Param("runId") String runId);

        @Select("SELECT * FROM run_input_requests "
                        + "WHERE run_id = #{runId} AND session_id = #{sessionId} AND status = 'pending' "
                        + "ORDER BY id ASC FOR UPDATE")
        @ResultMap("mybatis-plus_RunInputRequestEntity")
        List<RunInputRequestEntity> listPendingByRunIdForUpdate(
                        @Param("runId") String runId,
                        @Param("sessionId") String sessionId);

        @Select("SELECT * FROM run_input_requests "
                        + "WHERE run_id = #{runId} ORDER BY created_at ASC, id ASC")
        @ResultMap("mybatis-plus_RunInputRequestEntity")
        List<RunInputRequestEntity> listByRunId(@Param("runId") String runId);
}
