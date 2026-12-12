package com.athena.file.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 会话文件来源枚举：用户上传或沙箱/工具产物。
 */
public enum SessionFileSource implements CodedEnum {
    UPLOAD("upload"),
    ARTIFACT("artifact");

    @EnumValue
    private final String value;

    SessionFileSource(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static SessionFileSource fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (SessionFileSource source : values()) {
            if (source.value.equals(normalized)) {
                return source;
            }
        }
        throw new IllegalArgumentException("session_file_source_invalid: " + raw);
    }
}
