package com.athena.eval.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * 评测运行 judge_config_json 字段的强类型 JSONB TypeHandler。
 */
public class JudgeConfigTypeHandler extends JsonbTypeHandler<JudgeConfig> {

    public JudgeConfigTypeHandler() {
        super(new TypeReference<>() {});
    }
}
