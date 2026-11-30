package com.athena.llm.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.llm.entity.LlmModelProfileVersionEntity;

@Mapper
public interface LlmModelProfileVersionMapper extends BaseMapper<LlmModelProfileVersionEntity> {

    /**
     * 锁定未软删除的模型配置行。
     */
    @Select(
            "SELECT * FROM llm_model_profile_versions "
                    + "WHERE id = #{id} AND deleted_at IS NULL "
                    + "FOR UPDATE")
    LlmModelProfileVersionEntity selectActiveByIdForUpdate(@Param("id") String id);

    /**
     * 共享锁定已启用且未软删除的模型配置行（用于压缩策略绑定或 Run 创建并发防护）。
     */
    @Select(
            "SELECT * FROM llm_model_profile_versions "
                    + "WHERE id = #{id} AND enabled = true AND deleted_at IS NULL "
                    + "FOR SHARE")
    LlmModelProfileVersionEntity selectEnabledByIdForShare(@Param("id") String id);

    /**
     * 统计仍强引用指定模型配置的未软删除子智能体数量。
     */
    @Select(
            "SELECT COUNT(*) FROM subagents "
                    + "WHERE model_profile_id = #{profileId} AND deleted_at IS NULL")
    long countActiveSubagentsByModelProfileId(@Param("profileId") String profileId);
}
