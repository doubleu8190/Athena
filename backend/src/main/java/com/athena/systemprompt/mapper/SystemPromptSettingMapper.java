package com.athena.systemprompt.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.systemprompt.entity.SystemPromptSettingEntity;
import com.athena.systemprompt.enums.SystemPromptKind;

@Mapper
public interface SystemPromptSettingMapper extends BaseMapper<SystemPromptSettingEntity> {

    /**
     * 锁定指定类别当前指针行，确保 CAS 校验与版本切换原子执行。
     */
    @Select("SELECT * FROM system_prompt_settings WHERE kind = #{kind} FOR UPDATE")
    SystemPromptSettingEntity selectByKindForUpdate(@Param("kind") SystemPromptKind kind);
}
