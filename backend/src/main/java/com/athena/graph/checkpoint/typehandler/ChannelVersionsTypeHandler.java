package com.athena.graph.checkpoint.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.Map;

public class ChannelVersionsTypeHandler extends JsonbTypeHandler<Map<String, Long>> {

    public ChannelVersionsTypeHandler() {
        super(new TypeReference<Map<String, Long>>() {
        });
    }
}
