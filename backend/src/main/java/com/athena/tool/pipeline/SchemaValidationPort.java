package com.athena.tool.pipeline;

import java.util.Map;
import org.springframework.lang.Nullable;

/**
 * 工具参数 Schema 校验端口，用于在人工修订参数后重新校验参数合法性。
 */
@FunctionalInterface
public interface SchemaValidationPort {

    /**
     * 按 JSON Schema 校验工具调用参数。
     *
     * @param arguments 待校验的工具参数映射
     * @param schema    工具输入参数的 JSON Schema；为空或 {@code null} 时跳过校验
     * @return 校验失败时返回错误信息；校验通过时返回 {@code null}
     */
    @Nullable
    String validate(Map<String, Object> arguments, @Nullable Map<String, Object> schema);
}
