package com.athena.eval.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.eval.model.EvalCaseModels.ToolMockRule;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;

/**
 * 评测用例草稿 tool_mocks_json 字段的强类型 JSONB TypeHandler。
 */
public class ToolMockRuleListTypeHandler extends JsonbTypeHandler<List<ToolMockRule>> {

    public ToolMockRuleListTypeHandler() {
        super(new TypeReference<>() {});
    }
}
