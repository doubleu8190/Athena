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

                public static ValidationOutcome ok(Map<String, Object> arguments) {
                        return new ValidationOutcome(true, arguments, List.of(), null);
                }

                public static ValidationOutcome failed(List<String> errors) {
                        List<String> safe = errors != null && !errors.isEmpty()
                                        ? List.copyOf(errors) : List.of("参数校验失败");
                        return new ValidationOutcome(false, Map.of(), safe, String.join("; ", safe));
                }
        }

        ValidationOutcome validateMapArguments(
                        Map<String, Object> arguments, Map<String, Object> schemaMap, String rootPathPrefix);
}
