package com.athena.preference.enums;

import com.athena.common.enums.CodedEnum;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;
import org.springframework.http.HttpStatus;

/**
 * 显式记忆作用域枚举：个人或项目。
 */
public enum MemoryScope implements CodedEnum {
    PERSONAL("personal", "个人"),
    PROJECT("project", "项目");

    @EnumValue
    private final String value;

    private final String label;

    MemoryScope(String value, String label) {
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
    public static MemoryScope fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return PERSONAL;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (MemoryScope scope : values()) {
            if (scope.value.equals(normalized)) {
                return scope;
            }
        }
        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "memory_scope_invalid");
    }
}
