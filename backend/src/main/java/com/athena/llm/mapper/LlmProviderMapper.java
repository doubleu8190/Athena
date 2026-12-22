package com.athena.llm.mapper;

import com.athena.llm.entity.LlmProviderEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface LlmProviderMapper extends BaseMapper<LlmProviderEntity> {

    /**
     * 锁定未软删除的供应商实例行，用于串行化并发同步、编辑、启停与删除。
     */
    @Select(
            "SELECT * FROM llm_providers "
                    + "WHERE id = #{providerId} AND deleted_at IS NULL "
                    + "FOR UPDATE")
    LlmProviderEntity selectActiveByIdForUpdate(@Param("providerId") String providerId);

    /**
     * 查询未软删除的供应商实例。
     */
    @Select(
            "SELECT * FROM llm_providers "
                    + "WHERE id = #{providerId} AND deleted_at IS NULL")
    LlmProviderEntity selectActiveById(@Param("providerId") String providerId);

    /**
     * 统计指定供应商下未软删除的模型总数。
     */
    @Select(
            "SELECT COUNT(*) FROM llm_model_profile_versions "
                    + "WHERE provider_id = #{providerId} AND deleted_at IS NULL")
    long countActiveModelsByProviderId(@Param("providerId") String providerId);

    /**
     * 统计指定供应商下已启用且未软删除的模型总数。
     */
    @Select(
            "SELECT COUNT(*) FROM llm_model_profile_versions "
                    + "WHERE provider_id = #{providerId} AND enabled = true AND deleted_at IS NULL")
    long countEnabledModelsByProviderId(@Param("providerId") String providerId);

    /**
     * 统计仍引用该供应商下属模型的活跃子智能体数量。
     */
    @Select(
            "SELECT COUNT(*) FROM subagents s "
                    + "INNER JOIN llm_model_profile_versions m ON m.id = s.model_profile_id "
                    + "WHERE m.provider_id = #{providerId} "
                    + "AND m.deleted_at IS NULL "
                    + "AND s.deleted_at IS NULL")
    long countActiveSubagentsByProviderId(@Param("providerId") String providerId);

    /**
     * 检查当前默认对话模型是否归属于指定供应商。
     */
    @Select(
            "SELECT EXISTS ("
                    + "SELECT 1 FROM llm_default_model_profile d "
                    + "INNER JOIN llm_model_profile_versions m ON m.id = d.model_profile_id "
                    + "WHERE d.singleton_id = 1 AND m.provider_id = #{providerId} AND m.deleted_at IS NULL"
                    + ")")
    boolean isDefaultModelInProvider(@Param("providerId") String providerId);

    /**
     * 检查当前上下文压缩策略所用模型是否归属于指定供应商。
     */
    @Select(
            "SELECT EXISTS ("
                    + "SELECT 1 FROM llm_current_compression_policy c "
                    + "INNER JOIN llm_compression_policy_versions p ON p.id = c.policy_version_id "
                    + "INNER JOIN llm_model_profile_versions m ON m.id = p.compression_model_profile_id "
                    + "WHERE c.singleton_id = 1 AND m.provider_id = #{providerId} AND m.deleted_at IS NULL"
                    + ")")
    boolean isCompressionModelInProvider(@Param("providerId") String providerId);
}
