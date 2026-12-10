package com.athena.eval.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * 评测用例草稿 context_setup_json 字段的强类型 JSONB TypeHandler。
 */
public class ContextSetupTypeHandler extends JsonbTypeHandler<ContextSetup> {

    public ContextSetupTypeHandler() {
        super(new TypeReference<>() {});
    }
}
