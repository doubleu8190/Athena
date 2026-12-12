package com.athena.skill.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 技能存储格式枚举：纯 Markdown 或 ZIP 技能包。
 */
public enum SkillFormat implements CodedEnum {
    MARKDOWN("markdown"),
    PACKAGE("package");

    @EnumValue
    private final String value;

    SkillFormat(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static SkillFormat fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (SkillFormat format : values()) {
            if (format.value.equals(normalized)) {
                return format;
            }
        }
        throw new IllegalArgumentException("skill_format_invalid: " + raw);
    }
}
