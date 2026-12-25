package com.athena.config.typehandler;

import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.type.MappedTypes;

@MappedTypes(List.class)
public class JsonbListMapTypeHandler extends JsonbTypeHandler<List<Map<String, Object>>> {

    public JsonbListMapTypeHandler() {
        super(new TypeReference<>() {});
    }
}
