package com.athena.eval.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * 单条评测采样（eval_trials）执行状态枚举。
 */
public enum EvalTrialStatus implements CodedEnum {
    PENDING("pending"),
    RUNNING("running"),
    AWAITING_GRADING("awaiting_grading"),
    GRADING("grading"),
    COMPLETED("completed"),
    FAILED("failed"),
    TIMEOUT("timeout"),
    CANCELLED("cancelled");

    @EnumValue
    private final String value;

    EvalTrialStatus(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED || this == TIMEOUT || this == CANCELLED;
    }

    @JsonCreator
    public static EvalTrialStatus fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (EvalTrialStatus status : values()) {
            if (status.value.equals(normalized)) {
                return status;
            }
        }
        throw new IllegalArgumentException("eval_trial_status_invalid: " + raw);
    }
}
