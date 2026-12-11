package com.athena.eval.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;

/**
 * 评测用例草稿 turns_json 字段的强类型 JSONB TypeHandler。
 */
public class EvalTurnListTypeHandler extends JsonbTypeHandler<List<EvalTurn>> {

    public EvalTurnListTypeHandler() {
        super(new TypeReference<>() {});
    }
}
