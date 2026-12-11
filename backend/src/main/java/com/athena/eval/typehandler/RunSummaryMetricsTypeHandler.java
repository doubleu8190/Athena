package com.athena.eval.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * 评测运行 summary_metrics_json 字段的强类型 JSONB TypeHandler。
 */
public class RunSummaryMetricsTypeHandler extends JsonbTypeHandler<RunSummaryMetrics> {

    public RunSummaryMetricsTypeHandler() {
        super(new TypeReference<>() {});
    }
}
