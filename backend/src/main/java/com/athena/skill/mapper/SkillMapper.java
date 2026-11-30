package com.athena.skill.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.skill.entity.SkillEntity;

/**
 * 技能主表 Mapper。
 */
@Mapper
public interface SkillMapper extends BaseMapper<SkillEntity> {

    @Select("SELECT * FROM skills WHERE id = #{id} FOR UPDATE")
    SkillEntity selectByIdForUpdate(@Param("id") String id);
}
