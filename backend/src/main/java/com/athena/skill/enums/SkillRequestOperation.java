package com.athena.skill.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 技能版本创建请求操作类型枚举。
 */
public enum SkillRequestOperation implements CodedEnum {
    IMPORT("import"),
    ADD_VERSION("add_version"),
    PERSONAL_CREATE("personal_create"),
    PERSONAL_PUBLISH("personal_publish");

    @EnumValue
    private final String value;

    SkillRequestOperation(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static SkillRequestOperation fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (SkillRequestOperation op : values()) {
            if (op.value.equals(normalized)) {
                return op;
            }
        }
        throw new IllegalArgumentException("skill_request_operation_invalid: " + raw);
    }
}
