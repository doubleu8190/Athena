package com.athena.llm.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * 默认模型配置单行指针实体（对应 llm_default_model_profile 表）。
 */
@TableName("llm_default_model_profile")
public class LlmDefaultModelProfileEntity {

    @TableId
    private Integer singletonId;

    private String modelProfileId;

    public Integer getSingletonId() {
        return singletonId;
    }

    public void setSingletonId(Integer singletonId) {
        this.singletonId = singletonId;
    }

    public String getModelProfileId() {
        return modelProfileId;
    }

    public void setModelProfileId(String modelProfileId) {
        this.modelProfileId = modelProfileId;
    }
}
