package com.athena.knowledge.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * 文档解析输出文本块类型枚举。
 */
public enum TextBlockKind implements CodedEnum {
    TEXT("text"),
    CODE("code"),
    TABLE_ROW("table_row");

    @EnumValue
    private final String value;

    TextBlockKind(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static TextBlockKind fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (TextBlockKind kind : values()) {
            if (kind.value.equals(normalized)) {
                return kind;
            }
        }
        throw new IllegalArgumentException("text_block_kind_invalid: " + raw);
    }
}
