package com.athena.llm.mapper;

import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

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

    /**
     * 查询指定供应商下所有未软删除的模型配置。
     */
    @Select(
            "SELECT * FROM llm_model_profile_versions "
                    + "WHERE provider_id = #{providerId} AND deleted_at IS NULL "
                    + "ORDER BY created_at ASC, id ASC")
    List<LlmModelProfileVersionEntity> selectActiveByProviderId(
            @Param("providerId") String providerId);

    /**
     * 锁定指定供应商下所有未软删除的模型配置，用于同步与端点级联更新。
     */
    @Select(
            "SELECT * FROM llm_model_profile_versions "
                    + "WHERE provider_id = #{providerId} AND deleted_at IS NULL "
                    + "ORDER BY id ASC "
                    + "FOR UPDATE")
    List<LlmModelProfileVersionEntity> selectActiveByProviderIdForUpdate(
            @Param("providerId") String providerId);

    /**
     * 软删除指定供应商下全部活跃模型（前置校验已拦截默认模型、压缩策略与活跃子智能体引用）。
     */
    @Update(
            "UPDATE llm_model_profile_versions "
                    + "SET deleted_at = #{now}, updated_at = #{now} "
                    + "WHERE provider_id = #{providerId} AND deleted_at IS NULL")
    int softDeleteActiveByProviderId(
            @Param("providerId") String providerId, @Param("now") Instant now);

    /**
     * 查询对普通用户可见的模型目录（要求模型与所属供应商均未软删除且已启用）。
     */
    @Select(
            "SELECT m.* FROM llm_model_profile_versions m "
                    + "INNER JOIN llm_providers p ON p.id = m.provider_id "
                    + "WHERE m.deleted_at IS NULL "
                    + "AND m.enabled = true "
                    + "AND m.visible_to_users = true "
                    + "AND p.deleted_at IS NULL "
                    + "AND p.enabled = true "
                    + "ORDER BY m.created_at ASC, m.id ASC")
    List<LlmModelProfileVersionEntity> selectVisibleUserCatalogModels();
}
