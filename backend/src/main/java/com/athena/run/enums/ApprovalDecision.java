package com.athena.run.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 工具审批决策枚举：批准或拒绝。
 */
public enum ApprovalDecision implements CodedEnum {
    APPROVE("approve"),
    REJECT("reject");

    @EnumValue
    private final String value;

    ApprovalDecision(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static ApprovalDecision fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (ApprovalDecision decision : values()) {
            if (decision.value.equals(normalized)) {
                return decision;
            }
        }
        throw new IllegalArgumentException("approval_decision_invalid: " + raw);
    }
}
