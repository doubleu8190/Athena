package com.athena.config.typehandler;

import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;

/**
 * List&lt;String&gt; 与 PostgreSQL JSONB 列的双向映射处理器（用于 default_skill_ids、allowed_tool_ids 等字符串数组列）。
 */
public class StringListJsonbTypeHandler extends JsonbTypeHandler<List<String>> {

    public StringListJsonbTypeHandler() {
        super(new TypeReference<>() {});
    }
}
