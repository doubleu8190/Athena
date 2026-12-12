package com.athena.run.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 运行中用户提问请求状态枚举。
 */
public enum RunInputRequestStatus implements CodedEnum {
    PENDING("pending"),
    ANSWERED("answered"),
    CLOSED("closed");

    @EnumValue
    private final String value;

    RunInputRequestStatus(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static RunInputRequestStatus fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (RunInputRequestStatus status : values()) {
            if (status.value.equals(normalized)) {
                return status;
            }
        }
        throw new IllegalArgumentException("run_input_request_status_invalid: " + raw);
    }
}
