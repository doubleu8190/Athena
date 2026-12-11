package com.athena.eval.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * 评测运行 budget_config_json 字段的强类型 JSONB TypeHandler。
 */
public class BudgetConfigTypeHandler extends JsonbTypeHandler<BudgetConfig> {

    public BudgetConfigTypeHandler() {
        super(new TypeReference<>() {});
    }
}
