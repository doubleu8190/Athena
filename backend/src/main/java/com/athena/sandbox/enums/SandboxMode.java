package com.athena.sandbox.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * 沙盒执行模式枚举：本地子进程或远程隔离沙盒网关。
 */
public enum SandboxMode implements CodedEnum {
    LOCAL("local"),
    REMOTE("remote");

    @EnumValue
    private final String value;

    SandboxMode(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static SandboxMode fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (SandboxMode mode : values()) {
            if (mode.value.equals(normalized)) {
                return mode;
            }
        }
        throw new IllegalArgumentException("sandbox_mode_invalid: " + raw);
    }
}
