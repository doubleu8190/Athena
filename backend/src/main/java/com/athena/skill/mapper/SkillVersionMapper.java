package com.athena.skill.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.skill.entity.SkillVersionEntity;

/**
 * 技能版本表 Mapper。
 */
@Mapper
public interface SkillVersionMapper extends BaseMapper<SkillVersionEntity> {

    @Select("SELECT COALESCE(MAX(ordinal), 0) FROM skill_versions WHERE skill_id = #{skillId}")
    int selectMaxOrdinal(@Param("skillId") String skillId);
}
