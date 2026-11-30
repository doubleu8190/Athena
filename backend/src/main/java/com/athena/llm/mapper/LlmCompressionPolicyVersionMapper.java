package com.athena.llm.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;

@Mapper
public interface LlmCompressionPolicyVersionMapper
        extends BaseMapper<LlmCompressionPolicyVersionEntity> {}
