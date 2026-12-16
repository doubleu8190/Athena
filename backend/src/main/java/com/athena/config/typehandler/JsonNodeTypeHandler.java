package com.athena.config.typehandler;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.ibatis.type.MappedTypes;

@MappedTypes(JsonNode.class)
public class JsonNodeTypeHandler extends JsonbTypeHandler<JsonNode> {

    public JsonNodeTypeHandler() {
        super(new TypeReference<>() {});
    }
}
