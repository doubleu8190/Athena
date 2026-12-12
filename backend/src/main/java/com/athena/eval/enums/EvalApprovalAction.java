package com.athena.eval.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * 评测用例工具审批自动处置动作枚举。
 */
public enum EvalApprovalAction implements CodedEnum {
    APPROVE("approve"),
    REJECT("reject"),
    FAIL("fail");

    @EnumValue
    private final String value;

    EvalApprovalAction(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static EvalApprovalAction fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (EvalApprovalAction action : values()) {
            if (action.value.equals(normalized)) {
                return action;
            }
        }
        throw new IllegalArgumentException("eval_approval_action_invalid: " + raw);
    }
}
