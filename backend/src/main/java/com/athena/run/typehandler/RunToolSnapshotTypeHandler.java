package com.athena.run.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.run.model.RunSnapshotModels.RunToolSnapshot;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * runs.tool_snapshot 字段的强类型 JSONB TypeHandler。
 */
public class RunToolSnapshotTypeHandler extends JsonbTypeHandler<RunToolSnapshot> {

    public RunToolSnapshotTypeHandler() {
        super(new TypeReference<>() {});
    }
}
