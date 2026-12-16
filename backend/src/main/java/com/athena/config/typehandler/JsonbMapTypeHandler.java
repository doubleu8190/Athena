package com.athena.config.typehandler;

import com.fasterxml.jackson.core.type.TypeReference;
import java.util.Map;
import org.apache.ibatis.type.MappedTypes;

@MappedTypes(Map.class)
public class JsonbMapTypeHandler extends JsonbTypeHandler<Map<String, Object>> {

    public JsonbMapTypeHandler() {
        super(new TypeReference<>() {});
    }
}
