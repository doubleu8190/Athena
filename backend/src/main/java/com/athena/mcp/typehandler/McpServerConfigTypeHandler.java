package com.athena.mcp.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * MCP Server config_json 字段的强类型 JSONB TypeHandler。
 */
public class McpServerConfigTypeHandler extends JsonbTypeHandler<McpServerConfig> {

    public McpServerConfigTypeHandler() {
        super(new TypeReference<>() {});
    }

    @Override
    protected String serialize(McpServerConfig parameter) throws JsonProcessingException {
        // McpServerConfig 是无判别字段的 sealed interface，写入时需按具体实现类序列化
        return jsonbMapper().writeValueAsString(parameter);
    }
}
