package com.athena.config.typehandler;

import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;
import org.apache.ibatis.type.MappedTypes;

@MappedTypes(List.class)
public class JsonbListTypeHandler extends JsonbTypeHandler<List<Object>> {

    public JsonbListTypeHandler() {
        super(new TypeReference<>() {});
    }
}
