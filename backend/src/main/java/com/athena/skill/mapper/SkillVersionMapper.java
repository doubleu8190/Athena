package com.athena.skill.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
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

    @Select("""
            SELECT * FROM skill_versions
            WHERE skill_id = #{skillId}
            ORDER BY ordinal DESC
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<SkillVersionEntity> selectPageBySkillId(
            @Param("skillId") String skillId,
            @Param("limit") int limit,
            @Param("offset") long offset);

    @Select("SELECT COUNT(*) FROM skill_versions WHERE skill_id = #{skillId}")
    long countBySkillId(@Param("skillId") String skillId);
}
