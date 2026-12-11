package com.athena.run.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.run.model.RunSnapshotModels.RunUsage;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * runs.usage 字段的强类型 JSONB TypeHandler。
 */
public class RunUsageTypeHandler extends JsonbTypeHandler<RunUsage> {

    public RunUsageTypeHandler() {
        super(new TypeReference<>() {});
    }
}
