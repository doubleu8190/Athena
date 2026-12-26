package com.athena.eval.mapper;

import com.athena.eval.entity.EvalExperimentVariantEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface EvalExperimentVariantMapper extends BaseMapper<EvalExperimentVariantEntity> {

    @Select("SELECT * FROM eval_experiment_variants WHERE experiment_id = #{experimentId} ORDER BY is_control DESC, created_at ASC, id ASC")
    @ResultMap("mybatis-plus_EvalExperimentVariantEntity")
    List<EvalExperimentVariantEntity> listByExperimentId(@Param("experimentId") String experimentId);
}
