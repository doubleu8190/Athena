package com.athena.config.typehandler;

import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;

public class StringListJsonbTypeHandler extends JsonbTypeHandler<List<String>> {

    public StringListJsonbTypeHandler() {
        super(new TypeReference<>() {});
    }
}
