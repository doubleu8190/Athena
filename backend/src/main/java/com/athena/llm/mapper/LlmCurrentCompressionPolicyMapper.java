package com.athena.llm.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.entity.LlmCurrentCompressionPolicyEntity;

@Mapper
public interface LlmCurrentCompressionPolicyMapper
        extends BaseMapper<LlmCurrentCompressionPolicyEntity> {

    /**
     * 锁定当前压缩策略指针单行记录。
     */
    @Select("SELECT * FROM llm_current_compression_policy WHERE singleton_id = 1 FOR UPDATE")
    LlmCurrentCompressionPolicyEntity selectForUpdate();

    /**
     * 查询当前生效的压缩策略版本。
     */
    @Select(
            "SELECT v.* FROM llm_compression_policy_versions v "
                    + "INNER JOIN llm_current_compression_policy c ON c.policy_version_id = v.id "
                    + "WHERE c.singleton_id = 1")
    LlmCompressionPolicyVersionEntity selectCurrentPolicyVersion();

    /**
     * 原子写入或更新当前压缩策略指针。
     */
    @Insert(
            "INSERT INTO llm_current_compression_policy (singleton_id, policy_version_id) "
                    + "VALUES (1, #{policyVersionId}) "
                    + "ON CONFLICT (singleton_id) DO UPDATE SET policy_version_id = EXCLUDED.policy_version_id")
    int upsertCurrent(@Param("policyVersionId") String policyVersionId);
}
