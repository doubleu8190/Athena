package com.athena.eval.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * 评测用例草稿 approval_policy_json 字段的强类型 JSONB TypeHandler。
 */
public class ApprovalPolicyTypeHandler extends JsonbTypeHandler<ApprovalPolicy> {

    public ApprovalPolicyTypeHandler() {
        super(new TypeReference<>() {});
    }
}
