package com.athena.tool.runtime;

import com.athena.common.BuiltinToolIds;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.ToolProperties;
import com.athena.file.model.FileModels.SessionFileContentResponse;
import com.athena.file.model.FileModels.SessionFileListResponse;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.file.service.SessionFileService;
import com.athena.memory.enums.SaveMemoryStatus;
import com.athena.memory.model.MemoryModels;
import com.athena.memory.model.MemoryModels.SaveMemoryOutcome;
import com.athena.memory.model.MemoryModels.SearchMemoriesOutcome;
import com.athena.memory.service.MemoryService;
import com.athena.preference.enums.UserMemorySource;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.web.DomainException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 内置工具执行分发器（支持
 * memory_save/search/update/delete、list_session_files、read_session_file 等）。
 */
@Component
public class BuiltinToolExecutor {

    private static final Logger LOGGER = LoggerFactory.getLogger(BuiltinToolExecutor.class);
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private static final int DEFAULT_MEMORY_SEARCH_LIMIT = 8;
    private static final int DEFAULT_SESSION_FILE_LIST_LIMIT = 50;
    private static final int MAX_SESSION_FILE_LIST_LIMIT = 100;

    private static final String ERROR_TOOL_CONTEXT_INVALID = "tool_context_invalid";
    private static final String ERROR_TOOL_UNAVAILABLE = "tool_unavailable";
    private static final String ERROR_MEMORY_CONTENT_INVALID = "user_memory_content_invalid";
    private static final String ERROR_MEMORY_PROJECT_UNAVAILABLE = "memory_project_unavailable";
    private static final String ERROR_MEMORY_QUERY_INVALID = "memory_query_invalid";
    private static final String ERROR_MEMORY_DISABLED = "user_memory_disabled";
    private static final String ERROR_MEMORY_ID_INVALID = "memory_id_invalid";
    private static final String ERROR_MEMORY_UNAVAILABLE = "user_memory_unavailable";
    private static final String ERROR_SESSION_FILE_UNAVAILABLE = "session_file_unavailable";
    private static final String ERROR_SESSION_FILE_CURSOR_INVALID = "session_file_cursor_invalid";
    private static final String ERROR_SESSION_FILE_READ_FAILED = "session_file_read_failed";
    private static final String ERROR_SESSION_HISTORY_UNAVAILABLE = "session_history_unavailable";
    private static final String ERROR_SESSION_HISTORY_QUERY_INVALID = "session_history_query_invalid";
    private static final String ERROR_SESSION_HISTORY_SCOPE_INVALID = "session_history_scope_invalid";
    private static final String ERROR_SESSION_HISTORY_LIMIT_INVALID = "session_history_limit_invalid";
    private static final String ERROR_TOOL_CALL_ID_INVALID = "tool_call_id_invalid";
    private static final String ERROR_TOOL_CALL_ARGUMENTS_INVALID = "tool_call_arguments_invalid";
    private static final String ERROR_TOOL_CALL_PART_INVALID = "tool_call_part_invalid";
    private static final String ERROR_TOOL_CALL_QUERY_INVALID = "tool_call_query_invalid";
    private static final String ERROR_TOOL_CALL_OFFSET_INVALID = "tool_call_offset_invalid";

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

    private final SessionFileService sessionFileService;
    private final KnowledgeSearchHook knowledgeSearchHook;
    private final SessionHistoryRecallPort sessionHistoryRecallPort;
    private final MemoryService memoryService;
    private final ToolProperties toolProperties;

    @Autowired
    public BuiltinToolExecutor(
            SessionFileService sessionFileService,
            KnowledgeSearchHook knowledgeSearchHook,
            SessionHistoryRecallPort sessionHistoryRecallPort,
            MemoryService memoryService,
            ToolProperties toolProperties) {
        this.sessionFileService = sessionFileService;
        this.knowledgeSearchHook = knowledgeSearchHook;
        this.sessionHistoryRecallPort = sessionHistoryRecallPort;
        this.memoryService = memoryService;
        this.toolProperties = toolProperties != null ? toolProperties : ToolProperties.defaults();
    }

    ToolProperties getToolProperties() {
        return toolProperties;
    }

    public ToolExecutionResult execute(
            String toolIdentifier,
            BuiltinExecutionContext context,
            Map<String, Object> arguments) {
        if (context == null || isBlank(context.ownerId())) {
            return ToolExecutionResult.error(ERROR_TOOL_CONTEXT_INVALID, "执行上下文缺少有效用户标识。");
        }
        Map<String, Object> resolvedArguments = arguments != null ? arguments : Map.of();
        String normalizedIdentifier = toolIdentifier != null ? toolIdentifier.trim() : "";

        return switch (normalizedIdentifier) {
            case MEMORY_SAVE_TOOL_ID, "memory_save" ->
                executeSaveUserMemory(context, resolvedArguments);
            case MEMORY_SEARCH_TOOL_ID, "memory_search" ->
                executeMemorySearch(context, resolvedArguments);
            case MEMORY_UPDATE_TOOL_ID, "memory_update" ->
                executeMemoryUpdate(context, resolvedArguments);
            case MEMORY_DELETE_TOOL_ID, "memory_delete" ->
                executeMemoryDelete(context, resolvedArguments);
            case SESSION_FILE_LIST_TOOL_ID, "list_session_files" ->
                executeListSessionFiles(context, resolvedArguments);
            case SESSION_FILE_READ_TOOL_ID, "read_session_file" ->
                executeReadSessionFile(context, resolvedArguments);
            case KNOWLEDGE_SEARCH_TOOL_ID, "knowledge_search" ->
                knowledgeSearchHook.search(context, resolvedArguments);
            case SESSION_HISTORY_SEARCH_TOOL_ID, "search_session_history" ->
                executeSearchSessionHistory(context, resolvedArguments);
            case TOOL_CALL_RESULT_GET_TOOL_ID, "get_tool_call_result" ->
                executeGetToolCallResult(context, resolvedArguments);
            default -> ToolExecutionResult.error(ERROR_TOOL_UNAVAILABLE, "内置工具处理器不可用。");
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
                    .map(BuiltinToolExecutor::toMemoryDataMap)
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

    private ToolExecutionResult executeListSessionFiles(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (isBlank(context.chatSessionId())) {
            return ToolExecutionResult.error(ERROR_SESSION_FILE_UNAVAILABLE, "当前会话上下文不可用。");
        }
        try {
            int limit = parseBoundedInt(
                    arguments.get("limit"), DEFAULT_SESSION_FILE_LIST_LIMIT, 1, MAX_SESSION_FILE_LIST_LIMIT);
            Object rawAfterFileId = arguments.get("after_file_id");
            if (rawAfterFileId != null && !(rawAfterFileId instanceof String)) {
                return ToolExecutionResult.error(
                        ERROR_SESSION_FILE_CURSOR_INVALID, "after_file_id 必须是字符串。");
            }
            String afterFileId = rawAfterFileId instanceof String value ? value : null;
            SessionFileListResponse page = sessionFileService.list(
                    context.chatSessionId(), context.ownerId(), afterFileId, limit);
            List<Map<String, Object>> items = page.items().stream()
                    .map(BuiltinToolExecutor::sessionFileToMap)
                    .toList();
            Map<String, Object> listPayload = new LinkedHashMap<>();
            listPayload.put("items", items);
            listPayload.put("next_after_file_id", page.nextAfterFileId());
            return okResult("session_files_listed", "已列出当前会话文件。", listPayload);
        } catch (DomainException exception) {
            return ToolExecutionResult.error(exception.getCode(), "文件分页参数不合法或会话文件不可用。");
        } catch (IllegalArgumentException exception) {
            return ToolExecutionResult.error(ERROR_SESSION_FILE_CURSOR_INVALID, "文件分页参数不合法。");
        } catch (Exception exception) {
            LOGGER.warn("builtin_session_file_list_failed session_id={}", context.chatSessionId(), exception);
            return ToolExecutionResult.error(ERROR_SESSION_FILE_UNAVAILABLE, "会话文件暂时不可用。");
        }
    }

    private ToolExecutionResult executeReadSessionFile(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (isBlank(context.chatSessionId())) {
            return ToolExecutionResult.error(ERROR_SESSION_FILE_UNAVAILABLE, "当前会话上下文不可用。");
        }
        String fileId = optionalString(arguments, "file_id", null);
        if (isBlank(fileId)) {
            return ToolExecutionResult.error(ERROR_SESSION_FILE_READ_FAILED, "会话文件读取失败。");
        }
        try {
            int offset = parseBoundedInt(arguments.get("offset"), 0, 0, Integer.MAX_VALUE);
            int limitBytes = parseBoundedInt(
                    arguments.get("limit_bytes"),
                    SessionFileService.MAX_TEXT_READ_LIMIT,
                    1,
                    SessionFileService.MAX_TEXT_READ_LIMIT);
            SessionFileContentResponse response = sessionFileService.readText(
                    context.chatSessionId(), context.ownerId(), fileId, offset, limitBytes);
            Map<String, Object> fileContentPayload = new LinkedHashMap<>();
            fileContentPayload.put("file", sessionFileToMap(response.file()));
            fileContentPayload.put("source_kind", response.sourceKind());
            fileContentPayload.put("offset", response.offset());
            fileContentPayload.put("next_offset", response.nextOffset());
            fileContentPayload.put("content", response.content());
            fileContentPayload.put("eof", response.eof());
            fileContentPayload.put("truncated", response.truncated());
            return okResult("session_file_read", "已读取当前会话文件。", fileContentPayload);
        } catch (DomainException exception) {
            return ToolExecutionResult.error(exception.getCode(), sessionFileReadErrorMessage(exception.getCode()));
        } catch (IllegalArgumentException exception) {
            return ToolExecutionResult.error(ERROR_SESSION_FILE_READ_FAILED, "会话文件读取失败。");
        } catch (Exception exception) {
            LOGGER.warn("builtin_session_file_read_failed session_id={} file_id={}",
                    context.chatSessionId(), fileId, exception);
            return ToolExecutionResult.error(ERROR_SESSION_FILE_UNAVAILABLE, "会话文件暂时不可用。");
        }
    }

    private ToolExecutionResult executeSearchSessionHistory(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (isBlank(context.chatSessionId())) {
            return ToolExecutionResult.error(ERROR_SESSION_HISTORY_UNAVAILABLE, "当前会话上下文不可用。");
        }
        Object rawQuery = arguments.get("query");
        if (rawQuery != null && !(rawQuery instanceof String)) {
            return ToolExecutionResult.error(ERROR_SESSION_HISTORY_QUERY_INVALID, "query 必须是字符串。");
        }
        Object rawScope = arguments.get("scope");
        if (rawScope != null && !(rawScope instanceof String)) {
            return ToolExecutionResult.error(ERROR_SESSION_HISTORY_SCOPE_INVALID, "scope 必须是字符串。");
        }
        try {
            int limit = parseBoundedInt(
                    arguments.get("limit"),
                    toolProperties.effectiveHistorySearchDefaultLimit(),
                    1,
                    toolProperties.effectiveHistorySearchMaxLimit());
            Long startSeq = parseBoundedLong(arguments.get("start_seq"), null, 1L, Long.MAX_VALUE);
            Long endSeq = parseBoundedLong(arguments.get("end_seq"), null, 1L, Long.MAX_VALUE);
            Map<String, Object> historyPayload = sessionHistoryRecallPort.search(
                    context.chatSessionId(), context.ownerId(),
                    rawQuery instanceof String query ? query : null,
                    rawScope instanceof String scope ? scope : "all",
                    limit, startSeq, endSeq);
            return okResult("session_history_searched", "已检索当前会话历史记录。", historyPayload);
        } catch (DomainException exception) {
            return ToolExecutionResult.error(exception.getCode(), sessionHistoryErrorMessage(exception.getCode()));
        } catch (IllegalArgumentException exception) {
            return ToolExecutionResult.error(
                    ERROR_SESSION_HISTORY_LIMIT_INVALID, "检索数量限制或序号范围参数不合法。");
        } catch (Exception exception) {
            LOGGER.warn("builtin_session_history_search_failed session_id={}", context.chatSessionId(), exception);
            return ToolExecutionResult.error(ERROR_SESSION_HISTORY_UNAVAILABLE, "会话历史回查暂时不可用。");
        }
    }

    private ToolExecutionResult executeGetToolCallResult(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        Optional<ToolExecutionResult> validationError = validateGetToolCallResultArgs(context, arguments);
        if (validationError.isPresent()) {
            return validationError.get();
        }
        String toolCallId = optionalString(arguments, "tool_call_id", null);
        String part = optionalString(arguments, "part", "result");
        String query = optionalString(arguments, "query", null);
        try {
            int offset = parseBoundedInt(arguments.get("offset"), 0, 0, Integer.MAX_VALUE);
            boolean includeArguments = optionalBoolean(arguments, "include_arguments", offset == 0);
            int length = parseBoundedInt(
                    arguments.get("length"),
                    toolProperties.effectiveToolCallResultDefaultLength(),
                    1,
                    toolProperties.effectiveToolCallResultMaxLength());
            Map<String, Object> recallPayload = sessionHistoryRecallPort.getToolCallResult(
                    context.chatSessionId(), context.ownerId(), toolCallId,
                    part, includeArguments, offset, length, query);
            return okResult("tool_call_result_loaded", "已读取历史工具调用原值。", recallPayload);
        } catch (DomainException exception) {
            return ToolExecutionResult.error(exception.getCode(), sessionHistoryErrorMessage(exception.getCode()));
        } catch (IllegalArgumentException exception) {
            return ToolExecutionResult.error(ERROR_TOOL_CALL_OFFSET_INVALID, "分片读取偏移量或长度参数不合法。");
        } catch (Exception exception) {
            LOGGER.warn("builtin_tool_call_result_load_failed session_id={} tool_call_id={}",
                    context.chatSessionId(), toolCallId, exception);
            return ToolExecutionResult.error(ERROR_SESSION_HISTORY_UNAVAILABLE, "工具调用原值回查暂时不可用。");
        }
    }

    private static Optional<ToolExecutionResult> validateGetToolCallResultArgs(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (isBlank(context.chatSessionId())) {
            return Optional.of(ToolExecutionResult.error(
                    ERROR_SESSION_HISTORY_UNAVAILABLE, "当前会话上下文不可用。"));
        }
        if (isBlank(optionalString(arguments, "tool_call_id", null))) {
            return Optional.of(ToolExecutionResult.error(
                    ERROR_TOOL_CALL_ID_INVALID, "tool_call_id 不能为空。"));
        }
        Object rawIncludeArgs = arguments.get("include_arguments");
        if (rawIncludeArgs != null && !(rawIncludeArgs instanceof Boolean)) {
            return Optional.of(ToolExecutionResult.error(
                    ERROR_TOOL_CALL_ARGUMENTS_INVALID, "include_arguments 必须是布尔值。"));
        }
        Object rawPart = arguments.get("part");
        if (rawPart != null && !(rawPart instanceof String)) {
            return Optional.of(ToolExecutionResult.error(
                    ERROR_TOOL_CALL_PART_INVALID, "part 参数仅支持 result 或 arguments。"));
        }
        Object rawQuery = arguments.get("query");
        if (rawQuery != null && !(rawQuery instanceof String)) {
            return Optional.of(ToolExecutionResult.error(
                    ERROR_TOOL_CALL_QUERY_INVALID, "query 必须是字符串。"));
        }
        return Optional.empty();
    }

    private static String sessionHistoryErrorMessage(String code) {
        return switch (code) {
            case "session_history_not_found" -> "当前会话不存在或无权访问。";
            case ERROR_SESSION_HISTORY_SCOPE_INVALID -> "scope 参数仅支持 all、tool_calls 或 messages。";
            case "session_history_seq_range_invalid" -> "start_seq 不能大于 end_seq，请检查序号范围参数。";
            case "tool_call_not_found" -> "当前会话中未找到指定的工具调用记录。";
            case ERROR_TOOL_CALL_PART_INVALID -> "part 参数仅支持 result 或 arguments。";
            case ERROR_TOOL_CALL_OFFSET_INVALID -> "读取偏移量超出结果总长度或参数不合法。";
            default -> "会话历史或工具记录回查失败。";
        };
    }

    private static Map<String, Object> sessionFileToMap(SessionFileResponse file) {
        if (file == null) {
            return Map.of();
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", file.id());
        payload.put("session_id", file.sessionId());
        payload.put("source", file.source());
        payload.put("filename", file.filename());
        payload.put("label", file.label());
        payload.put("mime_type", file.mimeType());
        payload.put("size_bytes", file.sizeBytes());
        payload.put("extraction_status", file.extractionStatus());
        payload.put("extracted_text_bytes", file.extractedTextBytes());
        payload.put("extraction_error_code", file.extractionErrorCode());
        payload.put("created_at", file.createdAt() != null ? file.createdAt().toString() : null);
        return payload;
    }

    private static Long parseBoundedLong(Object rawValue, Long defaultValue, long min, long max) {
        if (rawValue == null) {
            return defaultValue;
        }
        if (!(rawValue instanceof Number numberValue) || rawValue instanceof Double || rawValue instanceof Float) {
            throw new IllegalArgumentException("invalid_number");
        }
        long parsedValue = numberValue.longValue();
        if (parsedValue < min || parsedValue > max) {
            throw new IllegalArgumentException("out_of_bounds");
        }
        return parsedValue;
    }

    private static int parseBoundedInt(Object rawValue, int defaultValue, int min, int max) {
        return parseBoundedLong(rawValue, (long) defaultValue, min, max).intValue();
    }

    private static String sessionFileReadErrorMessage(String code) {
        return switch (code) {
            case "session_file_not_found" -> "指定会话文件不存在或当前无权访问。";
            case "session_file_text_unavailable" -> "该文件类型不支持文本分片读取，或文本尚未提取完成。";
            case "session_file_offset_invalid" -> "文件读取偏移量或分片大小不合法。";
            default -> "文件文本读取范围或内容不合法。";
        };
    }

    private static String optionalString(Map<String, Object> arguments, String key, String defaultValue) {
        return arguments.get(key) instanceof String value ? value : defaultValue;
    }

    private static Boolean optionalBoolean(Map<String, Object> arguments, String key, Boolean defaultValue) {
        return arguments.get(key) instanceof Boolean value ? value : defaultValue;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
