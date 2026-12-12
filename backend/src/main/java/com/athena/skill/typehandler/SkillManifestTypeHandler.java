package com.athena.skill.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * SkillVersionEntity manifest 字段的强类型 JSONB TypeHandler。
 */
public class SkillManifestTypeHandler extends JsonbTypeHandler<SkillManifest> {

    public SkillManifestTypeHandler() {
        super(new TypeReference<>() {});
    }
}
