package com.athena.llm.client;

import java.util.Map;

/**
 * 协议无关的结构化 JSON Schema 输出约束。
 */
public record LlmJsonSchemaFormat(String name, Map<String, Object> schema, boolean strict) {

    public LlmJsonSchemaFormat {
        name = name != null ? name : "";
        schema = schema != null ? schema : Map.of();
    }
}
