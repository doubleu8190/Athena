package com.athena.systemprompt.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.systemprompt.entity.SystemPromptVersionEntity;
import com.athena.systemprompt.enums.SystemPromptKind;

@Mapper
public interface SystemPromptVersionMapper extends BaseMapper<SystemPromptVersionEntity> {

    @Select("SELECT * FROM system_prompt_versions WHERE id = #{id} AND kind = #{kind}")
    SystemPromptVersionEntity selectByIdAndKind(
            @Param("id") String id, @Param("kind") SystemPromptKind kind);
}
