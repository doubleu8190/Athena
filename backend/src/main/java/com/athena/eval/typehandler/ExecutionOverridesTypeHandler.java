package com.athena.eval.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.fasterxml.jackson.core.type.TypeReference;
import org.apache.ibatis.type.MappedTypes;

/**
 * 评测运行 execution_overrides_json 字段的强类型 JSONB TypeHandler。
 */
@MappedTypes(ExecutionOverrides.class)
public class ExecutionOverridesTypeHandler extends JsonbTypeHandler<ExecutionOverrides> {

    public ExecutionOverridesTypeHandler() {
        super(new TypeReference<>() {});
    }
}
