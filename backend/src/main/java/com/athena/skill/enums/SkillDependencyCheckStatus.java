package com.athena.skill.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * Skill Python 依赖检查结果状态枚举。
 */
public enum SkillDependencyCheckStatus implements CodedEnum {
    SATISFIED("satisfied"),
    UNSATISFIED("unsatisfied"),
    MISSING("missing"),
    ERROR("error"),
    UNKNOWN("unknown");

    @EnumValue
    private final String value;

    SkillDependencyCheckStatus(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static SkillDependencyCheckStatus fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (SkillDependencyCheckStatus status : values()) {
            if (status.value.equals(normalized)) {
                return status;
            }
        }
        throw new IllegalArgumentException("skill_dependency_check_status_invalid: " + raw);
    }
}
