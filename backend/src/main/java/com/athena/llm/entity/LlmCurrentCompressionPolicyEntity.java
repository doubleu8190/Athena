package com.athena.llm.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * 当前生效上下文压缩策略单行指针实体（对应 llm_current_compression_policy 表）。
 */
@TableName("llm_current_compression_policy")
public class LlmCurrentCompressionPolicyEntity {

    @TableId
    private Integer singletonId;

    private String policyVersionId;

    public Integer getSingletonId() {
        return singletonId;
    }

    public void setSingletonId(Integer singletonId) {
        this.singletonId = singletonId;
    }

    public String getPolicyVersionId() {
        return policyVersionId;
    }

    public void setPolicyVersionId(String policyVersionId) {
        this.policyVersionId = policyVersionId;
    }
}
