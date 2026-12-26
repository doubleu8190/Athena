package com.athena.eval.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

public enum EvalCaseKind implements CodedEnum {
    CONVERSATION("conversation"),
    CHECKPOINT_FORK("checkpoint_fork");

    @EnumValue
    private final String value;

    EvalCaseKind(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static EvalCaseKind fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return CONVERSATION;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (EvalCaseKind kind : values()) {
            if (kind.value.equals(normalized)) {
                return kind;
            }
        }
        throw new IllegalArgumentException("eval_case_kind_invalid: " + raw);
    }
}
