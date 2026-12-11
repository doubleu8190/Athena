package com.athena.skill.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;

/**
 * SkillExecutionEntity.result_artifacts 字段的强类型 JSONB TypeHandler。
 */
public class SavedArtifactListTypeHandler extends JsonbTypeHandler<List<SavedArtifactInfo>> {

    public SavedArtifactListTypeHandler() {
        super(new TypeReference<>() {});
    }
}
