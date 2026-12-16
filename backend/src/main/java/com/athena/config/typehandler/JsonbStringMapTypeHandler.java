package com.athena.config.typehandler;

import com.fasterxml.jackson.core.type.TypeReference;
import java.util.Map;

public class JsonbStringMapTypeHandler extends JsonbTypeHandler<Map<String, String>> {

    public JsonbStringMapTypeHandler() {
        super(new TypeReference<>() {});
    }
}
