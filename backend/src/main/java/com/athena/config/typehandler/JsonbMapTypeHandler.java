package com.athena.config.typehandler;

import com.fasterxml.jackson.core.type.TypeReference;
import java.util.Map;
import org.apache.ibatis.type.MappedTypes;

/**
 * Map&lt;String, Object&gt; 与 PostgreSQL JSONB 列的双向映射处理器。
 */
@MappedTypes(Map.class)
public class JsonbMapTypeHandler extends JsonbTypeHandler<Map<String, Object>> {

    public JsonbMapTypeHandler() {
        super(new TypeReference<>() {});
    }
}
