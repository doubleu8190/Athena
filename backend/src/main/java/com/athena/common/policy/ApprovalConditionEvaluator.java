package com.athena.common.policy;

import java.util.Map;

public interface ApprovalConditionEvaluator {

    boolean evaluate(String expression, Map<String, Object> state, Map<String, Object> args);
}
