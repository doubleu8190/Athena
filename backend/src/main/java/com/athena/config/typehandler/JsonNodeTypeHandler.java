package com.athena.config.typehandler;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.ibatis.type.MappedTypes;

/**
 * Jackson JsonNode 与 PostgreSQL JSONB 列的双向映射处理器。
 */
@MappedTypes(JsonNode.class)
public class JsonNodeTypeHandler extends JsonbTypeHandler<JsonNode> {

    public JsonNodeTypeHandler() {
        super(new TypeReference<>() {});
    }
}
