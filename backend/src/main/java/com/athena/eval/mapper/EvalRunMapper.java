package com.athena.eval.mapper;

import com.athena.eval.entity.EvalRunEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface EvalRunMapper extends BaseMapper<EvalRunEntity> {
    @Update("UPDATE eval_runs SET status = 'RUNNING', started_at = #{now}, updated_at = #{now} "
            + "WHERE id = #{id} AND status = 'QUEUED'")
    int markStarted(@Param("id") String id, @Param("now") Instant now);

    @Select("SELECT id FROM eval_runs WHERE id = #{id} FOR UPDATE")
    String lockRun(@Param("id") String id);

    @Select("SELECT id FROM eval_datasets WHERE id = #{id} FOR UPDATE")
    String lockDataset(@Param("id") String id);
}
