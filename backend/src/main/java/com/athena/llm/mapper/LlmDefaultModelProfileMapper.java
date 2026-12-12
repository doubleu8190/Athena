package com.athena.llm.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.llm.entity.LlmDefaultModelProfileEntity;

@Mapper
public interface LlmDefaultModelProfileMapper extends BaseMapper<LlmDefaultModelProfileEntity> {

    /**
     * 锁定默认模型指针单行记录。
     */
    @Select("SELECT * FROM llm_default_model_profile WHERE singleton_id = 1 FOR UPDATE")
    LlmDefaultModelProfileEntity selectForUpdate();

    /**
     * 查询当前未软删除的默认模型配置 ID。
     */
    @Select(
            "SELECT d.model_profile_id FROM llm_default_model_profile d "
                    + "INNER JOIN llm_model_profile_versions p ON p.id = d.model_profile_id "
                    + "WHERE d.singleton_id = 1 AND p.deleted_at IS NULL")
    String selectActiveDefaultProfileId();

    /**
     * 原子写入或更新默认模型指针。
     */
    @Insert(
            "INSERT INTO llm_default_model_profile (singleton_id, model_profile_id) "
                    + "VALUES (1, #{modelProfileId}) "
                    + "ON CONFLICT (singleton_id) DO UPDATE SET model_profile_id = EXCLUDED.model_profile_id")
    int upsertDefault(@Param("modelProfileId") String modelProfileId);
}
