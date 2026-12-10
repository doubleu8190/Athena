package com.athena.run.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.run.model.RunSnapshotModels.RunSkillSnapshot;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * runs.skill_snapshot 字段的强类型 JSONB TypeHandler。
 */
public class RunSkillSnapshotTypeHandler extends JsonbTypeHandler<RunSkillSnapshot> {

    public RunSkillSnapshotTypeHandler() {
        super(new TypeReference<>() {});
    }
}
