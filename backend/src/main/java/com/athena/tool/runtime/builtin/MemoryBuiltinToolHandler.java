package com.athena.tool.runtime.builtin;

import static com.athena.tool.runtime.BuiltinToolExecutor.MEMORY_DELETE_TOOL_ID;
import static com.athena.tool.runtime.BuiltinToolExecutor.MEMORY_SAVE_TOOL_ID;
import static com.athena.tool.runtime.BuiltinToolExecutor.MEMORY_SEARCH_TOOL_ID;
import static com.athena.tool.runtime.BuiltinToolExecutor.MEMORY_UPDATE_TOOL_ID;
import static com.athena.tool.runtime.BuiltinToolExecutor.okResult;
import static com.athena.tool.runtime.builtin.BuiltinToolArgumentSupport.isBlank;
import static com.athena.tool.runtime.builtin.BuiltinToolArgumentSupport.optionalBoolean;
import static com.athena.tool.runtime.builtin.BuiltinToolArgumentSupport.optionalString;

import com.athena.memory.enums.SaveMemoryStatus;
import com.athena.memory.model.MemoryModels;
import com.athena.memory.model.MemoryModels.SaveMemoryOutcome;
import com.athena.memory.model.MemoryModels.SearchMemoriesOutcome;
import com.athena.memory.service.MemoryService;
import com.athena.preference.enums.UserMemorySource;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.web.DomainException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class MemoryBuiltinToolHandler implements BuiltinToolHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(MemoryBuiltinToolHandler.class);
    private static final int DEFAULT_MEMORY_SEARCH_LIMIT = 8;

    private static final String ERROR_MEMORY_CONTENT_INVALID = "user_memory_content_invalid";
    private static final String ERROR_MEMORY_PROJECT_UNAVAILABLE = "memory_project_unavailable";
    private static final String ERROR_MEMORY_QUERY_INVALID = "memory_query_invalid";
    private static final String ERROR_MEMORY_DISABLED = "user_memory_disabled";
    private static final String ERROR_MEMORY_ID_INVALID = "memory_id_invalid";
    private static final String ERROR_MEMORY_UNAVAILABLE = "user_memory_unavailable";

    private static final Set<String> SUPPORTED_IDENTIFIERS = Set.of(
            MEMORY_SAVE_TOOL_ID, "memory_save",
            MEMORY_SEARCH_TOOL_ID, "memory_search",
            MEMORY_UPDATE_TOOL_ID, "memory_update",
            MEMORY_DELETE_TOOL_ID, "memory_delete");

    private final MemoryService memoryService;

    @Autowired
    public MemoryBuiltinToolHandler(MemoryService memoryService) {
        this.memoryService = memoryService;
    }

    @Override
    public Set<String> supportedIdentifiers() {
        return SUPPORTED_IDENTIFIERS;
    }

    @Override
    public ToolExecutionResult execute(
            String toolIdentifier,
            BuiltinExecutionContext context,
            Map<String, Object> arguments) {
        return switch (toolIdentifier) {
            case MEMORY_SAVE_TOOL_ID, "memory_save" -> executeSaveUserMemory(context, arguments);
            case MEMORY_SEARCH_TOOL_ID, "memory_search" -> executeMemorySearch(context, arguments);
            case MEMORY_UPDATE_TOOL_ID, "memory_update" -> executeMemoryUpdate(context, arguments);
            case MEMORY_DELETE_TOOL_ID, "memory_delete" -> executeMemoryDelete(context, arguments);
            default -> throw new IllegalArgumentException("Unsupported memory tool identifier: " + toolIdentifier);
        };
    }

    private ToolExecutionResult executeSaveUserMemory(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (!(arguments.get("content") instanceof String content)) {
            return ToolExecutionResult.error(
                    ERROR_MEMORY_CONTENT_INVALID,
                    "记忆内容不合法，需为 1 到 500 个字符且不能包含非法控制字符。");
        }
        String scope = optionalString(arguments, "scope", "personal");
        String category = optionalString(arguments, "category", "fact");
        Boolean pinned = optionalBoolean(arguments, "pinned", Boolean.FALSE);
        if ("project".equalsIgnoreCase(scope.trim()) && isBlank(context.projectId())) {
            return ToolExecutionResult.error(
                    ERROR_MEMORY_PROJECT_UNAVAILABLE,
                    "当前会话未绑定项目，无法保存项目级记忆；若需跨会话记住请使用 scope=personal。");
        }
        return runMemoryOp("记忆服务暂时不可用，未保存该条记忆。", () -> {
            SaveMemoryOutcome outcome = memoryService.saveMemory(
                    context.ownerId(), content, scope, context.projectId(), category, pinned,
                    UserMemorySource.CHAT_EXPLICIT, context.chatSessionId(), context.evalTrialId());
            Map<String, Object> memoryPayload = toMemoryDataMap(outcome.memory());
            memoryPayload.put("save_status", outcome.status().value());
            String summary = outcome.status() == SaveMemoryStatus.UNCHANGED
                    ? "相同内容的记忆已存在，未重复创建。"
                    : "已保存用户的长期记忆。";
            return okResult("user_memory_saved", summary, memoryPayload);
        });
    }

    private ToolExecutionResult executeMemorySearch(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (!(arguments.get("query") instanceof String query) || query.isBlank()) {
            return ToolExecutionResult.error(ERROR_MEMORY_QUERY_INVALID, "检索关键词不能为空。");
        }
        String scope = optionalString(arguments, "scope", "all");
        String category = optionalString(arguments, "category", null);
        int limit = arguments.get("limit") instanceof Number numberValue
                ? Math.max(1, Math.min(MemoryModels.MAX_TOOL_SEARCH_LIMIT, numberValue.intValue()))
                : DEFAULT_MEMORY_SEARCH_LIMIT;
        return runMemoryOp("记忆检索服务暂时不可用。", () -> {
            SearchMemoriesOutcome outcome = memoryService.searchMemories(
                    context.ownerId(), context.projectId(), query, scope, category, null,
                    limit, MemoryModels.TOOL_SEARCH_TIMEOUT_MS, true, context.evalTrialId());
            List<Map<String, Object>> items = outcome.items().stream()
                    .map(MemoryBuiltinToolHandler::toMemoryDataMap)
                    .toList();
            Map<String, Object> searchPayload = new LinkedHashMap<>();
            searchPayload.put("items", items);
            searchPayload.put("total", items.size());
            searchPayload.put("degraded", outcome.degraded());
            if (outcome.fallbackReason() != null) {
                searchPayload.put("fallback_reason", outcome.fallbackReason());
            }
            return okResult("memory_search_completed", "已完成记忆检索。", searchPayload);
        });
    }

    private ToolExecutionResult executeMemoryUpdate(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (isMemoryDisabledForContext(context)) {
            return ToolExecutionResult.error(ERROR_MEMORY_DISABLED, "用户已关闭记忆功能，无法更新记忆。");
        }
        String memoryId = optionalString(arguments, "memory_id", null);
        if (isBlank(memoryId)) {
            return ToolExecutionResult.error(ERROR_MEMORY_ID_INVALID, "必须提供有效的 memory_id。");
        }
        String content = optionalString(arguments, "content", null);
        String category = optionalString(arguments, "category", null);
        Boolean pinned = optionalBoolean(arguments, "pinned", null);
        return runMemoryOp("记忆更新暂时不可用。", () -> {
            UserMemoryResponse updated = memoryService.updateMemoryInContext(
                    context.ownerId(), context.projectId(), context.evalTrialId(),
                    memoryId.trim(), content, category, pinned);
            return okResult("memory_updated", "已更新指定记忆。", toMemoryDataMap(updated));
        });
    }

    private ToolExecutionResult executeMemoryDelete(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (isMemoryDisabledForContext(context)) {
            return ToolExecutionResult.error(ERROR_MEMORY_DISABLED, "用户已关闭记忆功能，无法删除记忆。");
        }
        String memoryId = optionalString(arguments, "memory_id", null);
        if (isBlank(memoryId)) {
            return ToolExecutionResult.error(ERROR_MEMORY_ID_INVALID, "必须提供有效的 memory_id。");
        }
        String normalizedMemoryId = memoryId.trim();
        return runMemoryOp("记忆删除暂时不可用。", () -> {
            memoryService.deleteMemoryInContext(
                    context.ownerId(), context.projectId(), context.evalTrialId(), normalizedMemoryId);
            return okResult("memory_deleted", "已删除指定记忆。",
                    Map.of("memory_id", normalizedMemoryId, "deleted", true));
        });
    }

    private boolean isMemoryDisabledForContext(BuiltinExecutionContext context) {
        return context.evalTrialId() == null && !memoryService.isMemoryEnabled(context.ownerId());
    }

    private static ToolExecutionResult runMemoryOp(
            String unavailableMessage, Supplier<ToolExecutionResult> action) {
        try {
            return action.get();
        } catch (DomainException exception) {
            return mapMemoryDomainError(exception);
        } catch (Exception exception) {
            LOGGER.warn("builtin_memory_tool_failed message={}", unavailableMessage, exception);
            return ToolExecutionResult.error(ERROR_MEMORY_UNAVAILABLE, unavailableMessage);
        }
    }

    private static Map<String, Object> toMemoryDataMap(UserMemoryResponse memory) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", memory.id());
        payload.put("content", memory.content());
        payload.put("scope", memory.scope() != null ? memory.scope().value() : null);
        if (memory.projectId() != null) {
            payload.put("project_id", memory.projectId());
        }
        if (memory.projectName() != null) {
            payload.put("project_name", memory.projectName());
        }
        payload.put("category", memory.category() != null ? memory.category().value() : null);
        payload.put("pinned", memory.pinned());
        payload.put("source", memory.source() != null ? memory.source().value() : null);
        payload.put("created_at", memory.createdAt() != null ? memory.createdAt().toString() : null);
        payload.put("updated_at", memory.updatedAt() != null ? memory.updatedAt().toString() : null);
        return payload;
    }

    private static ToolExecutionResult mapMemoryDomainError(DomainException exception) {
        return switch (exception.getCode()) {
            case ERROR_MEMORY_DISABLED ->
                ToolExecutionResult.error(ERROR_MEMORY_DISABLED, "用户已关闭记忆功能，未执行该操作。");
            case "user_memory_limit_reached" ->
                ToolExecutionResult.error(
                        "user_memory_limit_reached",
                        "用户的记忆数量已达上限（500 条），请提示用户在个人设置中清理后再保存。");
            case "memory_pinned_limit_reached" ->
                ToolExecutionResult.error(
                        "memory_pinned_limit_reached",
                        "当前作用域常驻记忆数量已达上限（20 条），可先取消置顶或以 pinned=false 保存。");
            case ERROR_MEMORY_CONTENT_INVALID ->
                ToolExecutionResult.error(
                        ERROR_MEMORY_CONTENT_INVALID,
                        "记忆内容不合法，需为 1 到 500 个字符且不能包含非法控制字符。");
            case "user_memory_not_found" ->
                ToolExecutionResult.error("user_memory_not_found", "未找到对应的记忆条目或无权访问。");
            case "project_not_found" ->
                ToolExecutionResult.error("project_not_found", "当前项目不存在或已删除。");
            case "memory_scope_invalid", "memory_category_invalid", "memory_update_empty" ->
                ToolExecutionResult.error(exception.getCode(), "记忆参数不合法，请检查 scope、category 或更新字段。");
            default -> ToolExecutionResult.error(ERROR_MEMORY_UNAVAILABLE, "记忆服务暂时不可用。");
        };
    }
}
