package com.athena.config;

import com.fasterxml.jackson.core.type.TypeReference;
import java.util.Collections;
import java.util.Map;

public final class JsonSchemas {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private JsonSchemas() {
    }

    public static Map<String, Object> parseObject(String json) {
        try {
            return Collections.unmodifiableMap(JacksonConfig.sharedJsonMapper().readValue(json, MAP_TYPE));
        } catch (Exception e) {
            throw new IllegalStateException("Invalid static JSON schema", e);
        }
    }
}
