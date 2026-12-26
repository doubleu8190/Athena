package com.athena.tool.runtime;

import com.athena.common.BuiltinToolIds;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.ToolProperties;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.builtin.BuiltinToolHandler;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class BuiltinToolExecutor {

    private static final Logger LOGGER = LoggerFactory.getLogger(BuiltinToolExecutor.class);
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private static final String ERROR_TOOL_CONTEXT_INVALID = "tool_context_invalid";
    private static final String ERROR_TOOL_UNAVAILABLE = "tool_unavailable";

    public static final String MEMORY_SAVE_TOOL_ID = BuiltinToolIds.MEMORY_SAVE_TOOL_ID;
    public static final String MEMORY_SEARCH_TOOL_ID = BuiltinToolIds.MEMORY_SEARCH_TOOL_ID;
    public static final String MEMORY_UPDATE_TOOL_ID = BuiltinToolIds.MEMORY_UPDATE_TOOL_ID;
    public static final String MEMORY_DELETE_TOOL_ID = BuiltinToolIds.MEMORY_DELETE_TOOL_ID;
    public static final String SESSION_FILE_LIST_TOOL_ID = BuiltinToolIds.SESSION_FILE_LIST_TOOL_ID;
    public static final String SESSION_FILE_READ_TOOL_ID = BuiltinToolIds.SESSION_FILE_READ_TOOL_ID;
    public static final String KNOWLEDGE_SEARCH_TOOL_ID = BuiltinToolIds.KNOWLEDGE_SEARCH_TOOL_ID;
    public static final String SESSION_HISTORY_SEARCH_TOOL_ID = BuiltinToolIds.SESSION_HISTORY_SEARCH_TOOL_ID;
    public static final String TOOL_CALL_RESULT_GET_TOOL_ID = BuiltinToolIds.TOOL_CALL_RESULT_GET_TOOL_ID;

    public record BuiltinExecutionContext(
            String ownerId,
            String chatSessionId,
            String projectId,
            List<String> knowledgeBaseIds,
            String evalTrialId,
            RetrievalOptions retrieval) {
    }

    public static ToolExecutionResult okResult(
            String code, String message, Map<String, Object> data) {
        Map<String, Object> safePayload = data != null ? data : Map.of();
        String outputText;
        try {
            outputText = JSON_MAPPER.writeValueAsString(safePayload);
        } catch (JsonProcessingException exception) {
            LOGGER.warn("builtin_tool_result_serialize_failed code={}", code, exception);
            outputText = message != null ? message : "";
        }
        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("status", "ok");
        outcome.put("code", code);
        outcome.put("summary", message);
        outcome.put("data", safePayload);
        outcome.put("truncated", false);
        return ToolExecutionResult.ok(outputText, outcome);
    }

    @FunctionalInterface
    public interface KnowledgeSearchHook {
        ToolExecutionResult search(
                BuiltinExecutionContext context, Map<String, Object> arguments);
    }

    private final Map<String, BuiltinToolHandler> handlersByIdentifier;
    private final ToolProperties toolProperties;

    @Autowired
    public BuiltinToolExecutor(
            List<BuiltinToolHandler> handlers,
            ToolProperties toolProperties) {
        this.handlersByIdentifier = indexHandlers(handlers);
        this.toolProperties = toolProperties != null ? toolProperties : ToolProperties.defaults();
    }

    ToolProperties getToolProperties() {
        return toolProperties;
    }

    public ToolExecutionResult execute(
            String toolIdentifier,
            BuiltinExecutionContext context,
            Map<String, Object> arguments) {
        if (context == null || context.ownerId() == null || context.ownerId().isBlank()) {
            return ToolExecutionResult.error(ERROR_TOOL_CONTEXT_INVALID, "执行上下文缺少有效用户标识。");
        }
        String normalizedIdentifier = toolIdentifier != null ? toolIdentifier.trim() : "";
        BuiltinToolHandler handler = handlersByIdentifier.get(normalizedIdentifier);
        if (handler == null) {
            return ToolExecutionResult.error(ERROR_TOOL_UNAVAILABLE, "内置工具处理器不可用。");
        }
        Map<String, Object> resolvedArguments = arguments != null ? arguments : Map.of();
        return handler.execute(normalizedIdentifier, context, resolvedArguments);
    }

    private static Map<String, BuiltinToolHandler> indexHandlers(List<BuiltinToolHandler> handlers) {
        Map<String, BuiltinToolHandler> index = new LinkedHashMap<>();
        for (BuiltinToolHandler handler : handlers) {
            for (String identifier : handler.supportedIdentifiers()) {
                BuiltinToolHandler previous = index.putIfAbsent(identifier, handler);
                if (previous != null) {
                    // 启动期快速失败，避免不同处理器静默覆盖同一工具标识
                    throw new IllegalStateException("Duplicate builtin tool handler for identifier: " + identifier);
                }
            }
        }
        return Map.copyOf(index);
    }
}
