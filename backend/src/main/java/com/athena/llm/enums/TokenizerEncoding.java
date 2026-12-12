package com.athena.llm.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * LLM 分词器编码枚举。
 */
public enum TokenizerEncoding implements CodedEnum {
    CL100K_BASE("cl100k_base"),
    O200K_BASE("o200k_base");

    @EnumValue
    private final String value;

    TokenizerEncoding(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static TokenizerEncoding fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (TokenizerEncoding encoding : values()) {
            if (encoding.value.equals(normalized)) {
                return encoding;
            }
        }
        throw new IllegalArgumentException("tokenizer_encoding_invalid: " + raw);
    }
}
