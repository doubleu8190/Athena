package com.athena.preference.enums;

import com.athena.common.enums.CodedEnum;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;
import org.springframework.http.HttpStatus;

/**
 * 显式记忆分类枚举：偏好、事实、决策、经历。
 */
public enum MemoryCategory implements CodedEnum {
    PREFERENCE("preference", "偏好"),
    FACT("fact", "事实"),
    DECISION("decision", "决策"),
    EXPERIENCE("experience", "经历");

    @EnumValue
    private final String value;

    private final String label;

    MemoryCategory(String value, String label) {
        this.value = value;
        this.label = label;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    public String label() {
        return label;
    }

    @JsonCreator
    public static MemoryCategory fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return FACT;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (MemoryCategory cat : values()) {
            if (cat.value.equals(normalized)) {
                return cat;
            }
        }
        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "memory_category_invalid");
    }
}
