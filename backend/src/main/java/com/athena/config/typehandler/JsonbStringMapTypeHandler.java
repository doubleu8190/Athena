package com.athena.config.typehandler;

import com.fasterxml.jackson.core.type.TypeReference;
import java.util.Map;

/**
 * Map&lt;String, String&gt; 与 PostgreSQL JSONB 列的双向映射处理器（用于 parameter_labels_json、result_labels_json 等键值标签映射列）。
 */
public class JsonbStringMapTypeHandler extends JsonbTypeHandler<Map<String, String>> {

    public JsonbStringMapTypeHandler() {
        super(new TypeReference<>() {});
    }
}
