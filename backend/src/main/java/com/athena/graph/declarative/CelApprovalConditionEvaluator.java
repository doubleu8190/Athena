package com.athena.graph.declarative;

import com.athena.common.policy.ApprovalConditionEvaluator;
import java.util.Map;

public final class CelApprovalConditionEvaluator implements ApprovalConditionEvaluator {

    private final CelExpressionEngine engine = new CelExpressionEngine();

    @Override
    public boolean evaluate(String expression, Map<String, Object> state, Map<String, Object> args) {
        return engine.evalBoolean(expression, state, args, Map.of());
    }
}
