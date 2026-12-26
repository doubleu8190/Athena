package com.athena.graph.projection;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface RunStepMetricMapper extends BaseMapper<RunStepMetricEntity> {

    @Select("SELECT * FROM run_step_metrics "
            + "WHERE run_id = #{runId} "
            + "ORDER BY checkpoint_ns ASC, superstep ASC, created_at ASC, id ASC")
    @ResultMap("mybatis-plus_RunStepMetricEntity")
    List<RunStepMetricEntity> listByRunId(@Param("runId") String runId);

    @Select("SELECT * FROM run_step_metrics "
            + "WHERE run_id = #{runId} AND reasoning_text IS NOT NULL AND reasoning_text <> '' "
            + "AND superstep > #{afterRound} "
            + "ORDER BY superstep ASC, created_at ASC, id ASC "
            + "LIMIT #{limitPlusOne}")
    @ResultMap("mybatis-plus_RunStepMetricEntity")
    List<RunStepMetricEntity> listReasoningRounds(
            @Param("runId") String runId,
            @Param("afterRound") int afterRound,
            @Param("limitPlusOne") int limitPlusOne);

    @Select("<script>"
            + "SELECT DISTINCT run_id FROM run_step_metrics "
            + "WHERE reasoning_text IS NOT NULL AND reasoning_text &lt;&gt; '' "
            + "AND run_id IN "
            + "<foreach collection='runIds' item='rid' open='(' separator=',' close=')'>#{rid}</foreach>"
            + "</script>")
    List<String> listRunIdsWithReasoning(@Param("runIds") List<String> runIds);
}
