package com.athena.common;

import java.util.List;
import java.util.Map;

/**
 * 通用 JSON Schema 参数映射校验端口，供跨模块解耦参数校验而不依赖 tool 模块实现。
 */
public interface JsonSchemaArgumentsValidator {

        record ValidationOutcome(
                        boolean valid,
                        Map<String, Object> arguments,
                        List<String> errors,
                        String errorMessage) {
        }

        ValidationOutcome validateMapArguments(
                        Map<String, Object> arguments, Map<String, Object> schemaMap, String rootPathPrefix);
}
