package com.athena.eval.mapper;

import com.athena.eval.entity.EvalExperimentEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface EvalExperimentMapper extends BaseMapper<EvalExperimentEntity> {

    @Select("SELECT * FROM eval_experiments ORDER BY created_at DESC, id DESC LIMIT #{limit} OFFSET #{offset}")
    @ResultMap("mybatis-plus_EvalExperimentEntity")
    List<EvalExperimentEntity> listPaged(@Param("limit") int limit, @Param("offset") int offset);

    @Select("SELECT COUNT(*) FROM eval_experiments")
    long countAll();
}
