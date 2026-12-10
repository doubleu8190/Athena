package com.athena.eval.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.eval.model.EvalTrialModels.TrajectorySummary;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * 评测 Trial trajectory_summary_json 字段的强类型 JSONB TypeHandler。
 */
public class TrajectorySummaryTypeHandler extends JsonbTypeHandler<TrajectorySummary> {

    public TrajectorySummaryTypeHandler() {
        super(new TypeReference<>() {});
    }
}
