package com.athena.eval.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * 评测用例工具 Mock 响应状态枚举。
 */
public enum EvalMockStatus implements CodedEnum {
    SUCCESS("success"),
    ERROR("error"),
    FAILED("failed");

    @EnumValue
    private final String value;

    EvalMockStatus(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    public boolean isError() {
        return this == ERROR || this == FAILED;
    }

    @JsonCreator
    public static EvalMockStatus fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (EvalMockStatus status : values()) {
            if (status.value.equals(normalized)) {
                return status;
            }
        }
        throw new IllegalArgumentException("eval_mock_status_invalid: " + raw);
    }
}
