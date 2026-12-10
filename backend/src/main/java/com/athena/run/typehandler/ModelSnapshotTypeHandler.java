package com.athena.run.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * runs.model_snapshot_json 字段的强类型 JSONB TypeHandler。
 */
public class ModelSnapshotTypeHandler extends JsonbTypeHandler<ModelSnapshot> {

    public ModelSnapshotTypeHandler() {
        super(new TypeReference<>() {});
    }
}
