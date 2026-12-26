package com.athena.eval.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

public enum EvalExperimentStatus implements CodedEnum {
    QUEUED("queued"),
    RUNNING("running"),
    COMPLETED("completed"),
    PARTIAL_FAILED("partial_failed"),
    FAILED("failed"),
    CANCELLED("cancelled");

    @EnumValue
    private final String value;

    EvalExperimentStatus(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    public boolean isTerminal() {
        return this == COMPLETED || this == PARTIAL_FAILED || this == FAILED || this == CANCELLED;
    }

    @JsonCreator
    public static EvalExperimentStatus fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (EvalExperimentStatus status : values()) {
            if (status.value.equals(normalized)) {
                return status;
            }
        }
        throw new IllegalArgumentException("eval_experiment_status_invalid: " + raw);
    }
}
