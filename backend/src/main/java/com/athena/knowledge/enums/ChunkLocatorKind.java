package com.athena.knowledge.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * 知识片段定位器来源类型枚举。
 */
public enum ChunkLocatorKind implements CodedEnum {
    TEXT("text"),
    MARKDOWN("markdown"),
    MD("md"),
    CSV("csv"),
    JSON("json"),
    PDF("pdf"),
    XLSX("xlsx"),
    PPTX("pptx"),
    DOCX("docx"),
    OCR("ocr"),
    IMAGE("image");

    @EnumValue
    private final String value;

    ChunkLocatorKind(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static ChunkLocatorKind fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (ChunkLocatorKind kind : values()) {
            if (kind.value.equals(normalized)) {
                return kind;
            }
        }
        throw new IllegalArgumentException("chunk_locator_kind_invalid: " + raw);
    }
}
