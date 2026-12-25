package com.athena.run.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 运行请求幂等操作类型枚举。
 */
public enum RunRequestOperation implements CodedEnum {
    SUBMIT("submit"),
    ANSWER("answer"),
    RETRY("retry"),
    DECIDE_TOOL_APPROVAL("decide_tool_approval"),
    SUBMIT_INTERACTIONS("submit_interactions");

    @EnumValue
    private final String value;

    RunRequestOperation(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static RunRequestOperation fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (RunRequestOperation op : values()) {
            if (op.value.equals(normalized)) {
                return op;
            }
        }
        throw new IllegalArgumentException("run_request_operation_invalid: " + raw);
    }
}
