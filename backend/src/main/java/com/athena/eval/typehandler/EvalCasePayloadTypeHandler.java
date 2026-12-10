package com.athena.eval.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * 评测版本冻结用例 payload_json 字段的强类型 JSONB TypeHandler。
 */
public class EvalCasePayloadTypeHandler extends JsonbTypeHandler<EvalCasePayload> {

    public EvalCasePayloadTypeHandler() {
        super(new TypeReference<>() {});
    }
}
