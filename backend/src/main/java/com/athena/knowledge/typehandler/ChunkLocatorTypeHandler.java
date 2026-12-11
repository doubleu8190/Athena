package com.athena.knowledge.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * 知识分片 locator 字段的强类型 JSONB TypeHandler。
 */
public class ChunkLocatorTypeHandler extends JsonbTypeHandler<ChunkLocator> {

    public ChunkLocatorTypeHandler() {
        super(new TypeReference<>() {});
    }
}
