package com.athena.graph.projection;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;

public class MessagePartListTypeHandler extends JsonbTypeHandler<List<MessagePart>> {

    public MessagePartListTypeHandler() {
        super(new TypeReference<List<MessagePart>>() {
        });
    }
}
