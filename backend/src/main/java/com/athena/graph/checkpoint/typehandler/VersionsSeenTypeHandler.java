package com.athena.graph.checkpoint.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.Map;

public class VersionsSeenTypeHandler extends JsonbTypeHandler<Map<String, Map<String, Long>>> {

    public VersionsSeenTypeHandler() {
        super(new TypeReference<Map<String, Map<String, Long>>>() {
        });
    }
}
