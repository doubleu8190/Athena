package com.athena.message.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.message.model.MessagePart;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;
import org.apache.ibatis.type.MappedTypes;

/**
 * {@code List<MessagePart>} 与 PostgreSQL JSONB 列的双向映射处理器。
 */
@MappedTypes(List.class)
public class MessagePartListTypeHandler extends JsonbTypeHandler<List<MessagePart>> {

    public MessagePartListTypeHandler() {
        super(new TypeReference<>() {});
    }
}
