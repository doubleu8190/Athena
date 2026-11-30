package com.athena.subagent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import com.athena.subagent.entity.SubagentEntity;

/**
 * Subagent 配置表 Mapper。
 */
@Mapper
public interface SubagentMapper extends BaseMapper<SubagentEntity> {

    @Select("SELECT * FROM subagents WHERE id = #{id} FOR UPDATE")
    @ResultMap("mybatis-plus_SubagentEntity")
    SubagentEntity selectByIdForUpdate(@Param("id") String id);
}
