package com.athena.eval.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;

/**
 * 评测用例草稿 graders_json 字段的强类型 JSONB TypeHandler。
 */
public class GraderSpecListTypeHandler extends JsonbTypeHandler<List<GraderSpec>> {

    public GraderSpecListTypeHandler() {
        super(new TypeReference<>() {});
    }
}
