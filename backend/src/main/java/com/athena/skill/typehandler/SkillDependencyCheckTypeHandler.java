package com.athena.skill.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.skill.model.SkillModels.SkillDependencyCheckResponse;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * SkillVersionEntity / SkillExecutionEntity dependency_check 字段的强类型 JSONB TypeHandler。
 */
public class SkillDependencyCheckTypeHandler
        extends JsonbTypeHandler<SkillDependencyCheckResponse> {

    public SkillDependencyCheckTypeHandler() {
        super(new TypeReference<>() {});
    }
}
