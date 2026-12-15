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
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 内置工具执行分发器（支持
 * memory_save/search/update/delete、list_session_files、read_session_file 等）。
 */
@Component
public class BuiltinToolExecutor {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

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
        Map<String, Object> safeData = data != null ? data : Map.of();
        String outputText;
        try {
            outputText = JSON_MAPPER.writeValueAsString(safeData);
        } catch (Exception e) {
            outputText = message != null ? message : "";
        }
        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("status", "ok");
        outcome.put("code", code);
        outcome.put("summary", message);
        outcome.put("data", safeData);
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
        this.toolProperties = toolProperties != null ? toolProperties : new ToolProperties();
    }

    public BuiltinToolExecutor(
            SessionFileService sessionFileService,
            KnowledgeSearchHook knowledgeSearchHook,
            SessionHistoryRecallPort sessionHistoryRecallPort,
            MemoryService memoryService) {
        this(
                sessionFileService,
                knowledgeSearchHook,
                sessionHistoryRecallPort,
                memoryService,
                new ToolProperties());
    }

    ToolProperties getToolProperties() {
        return toolProperties;
    }

    /**
     * 按工具标识或模型名称分发执行内置工具（内置记忆与会话文件工具均免审批）。
     */
    public ToolExecutionResult execute(
            String toolIdentifier,
            BuiltinExecutionContext context,
            Map<String, Object> arguments) {
        if (context == null || context.ownerId() == null || context.ownerId().isBlank()) {
            return ToolExecutionResult.error("tool_context_invalid", "执行上下文缺少有效用户标识。");
        }
        Map<String, Object> safeArgs = arguments != null ? arguments : Map.of();
        String key = toolIdentifier != null ? toolIdentifier.trim() : "";

        return switch (key) {
            case MEMORY_SAVE_TOOL_ID, "memory_save" ->
                executeSaveUserMemory(context, safeArgs);
            case MEMORY_SEARCH_TOOL_ID, "memory_search" ->
                executeMemorySearch(context, safeArgs);
            case MEMORY_UPDATE_TOOL_ID, "memory_update" ->
                executeMemoryUpdate(context, safeArgs);
            case MEMORY_DELETE_TOOL_ID, "memory_delete" ->
                executeMemoryDelete(context, safeArgs);
            case SESSION_FILE_LIST_TOOL_ID, "list_session_files" ->
                executeListSessionFiles(context, safeArgs);
            case SESSION_FILE_READ_TOOL_ID, "read_session_file" ->
                executeReadSessionFile(context, safeArgs);
            case KNOWLEDGE_SEARCH_TOOL_ID, "knowledge_search" ->
                executeKnowledgeSearch(context, safeArgs);
            case SESSION_HISTORY_SEARCH_TOOL_ID, "search_session_history" ->
                executeSearchSessionHistory(context, safeArgs);
            case TOOL_CALL_RESULT_GET_TOOL_ID, "get_tool_call_result" ->
                executeGetToolCallResult(context, safeArgs);
            default -> ToolExecutionResult.error("tool_unavailable", "内置工具处理器不可用。");
        };
    }

    private ToolExecutionResult executeSaveUserMemory(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        Object rawContent = arguments.get("content");
        if (!(rawContent instanceof String content)) {
            return ToolExecutionResult.error(
                    "user_memory_content_invalid",
                    "记忆内容不合法，需为 1 到 500 个字符且不能包含非法控制字符。");
        }
        String scope = arguments.get("scope") instanceof String s ? s : "personal";
        String category = arguments.get("category") instanceof String c ? c : "fact";
        Boolean pinned = arguments.get("pinned") instanceof Boolean b ? b : Boolean.FALSE;

        if ("project".equalsIgnoreCase(scope.trim())
                && (context.projectId() == null || context.projectId().isBlank())) {
            return ToolExecutionResult.error(
                    "memory_project_unavailable",
                    "当前会话未绑定项目，无法保存项目级记忆；若需跨会话记住请使用 scope=personal。");
        }

        try {
            SaveMemoryOutcome outcome = memoryService.saveMemory(
                    context.ownerId(),
                    content,
                    scope,
                    context.projectId(),
                    category,
                    pinned,
                    UserMemorySource.CHAT_EXPLICIT,
                    context.chatSessionId(),
                    context.evalTrialId());
            UserMemoryResponse memory = outcome.memory();
            Map<String, Object> data = toMemoryDataMap(memory);
            data.put("save_status", outcome.status().value());
            String msg = outcome.status() == SaveMemoryStatus.UNCHANGED
                    ? "相同内容的记忆已存在，未重复创建。"
                    : "已保存用户的长期记忆。";
            return okResult("user_memory_saved", msg, data);
        } catch (DomainException e) {
            return mapMemoryDomainError(e);
        } catch (Exception e) {
            return ToolExecutionResult.error(
                    "user_memory_unavailable", "记忆服务暂时不可用，未保存该条记忆。");
        }
    }

    private ToolExecutionResult executeMemorySearch(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        Object rawQuery = arguments.get("query");
        if (!(rawQuery instanceof String query) || query.isBlank()) {
            return ToolExecutionResult.error("memory_query_invalid", "检索关键词不能为空。");
        }
        String scope = arguments.get("scope") instanceof String s ? s : "all";
        String category = arguments.get("category") instanceof String c ? c : null;
        int limit = 8;
        if (arguments.get("limit") instanceof Number num) {
            limit = Math.max(1, Math.min(MemoryModels.MAX_TOOL_SEARCH_LIMIT, num.intValue()));
        }
        try {
            SearchMemoriesOutcome outcome = memoryService.searchMemories(
                    context.ownerId(),
                    context.projectId(),
                    query,
                    scope,
                    category,
                    null,
                    limit,
                    MemoryModels.TOOL_SEARCH_TIMEOUT_MS,
                    true,
                    context.evalTrialId());
            List<Map<String, Object>> items = new ArrayList<>(outcome.items().size());
            for (UserMemoryResponse item : outcome.items()) {
                items.add(toMemoryDataMap(item));
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("items", items);
            data.put("total", items.size());
            data.put("degraded", outcome.degraded());
            if (outcome.fallbackReason() != null) {
                data.put("fallback_reason", outcome.fallbackReason());
            }
            return okResult("memory_search_completed", "已完成记忆检索。", data);
        } catch (DomainException e) {
            return mapMemoryDomainError(e);
        } catch (Exception e) {
            return ToolExecutionResult.error("user_memory_unavailable", "记忆检索服务暂时不可用。");
        }
    }

    private ToolExecutionResult executeMemoryUpdate(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (context.evalTrialId() == null && !memoryService.isMemoryEnabled(context.ownerId())) {
            return ToolExecutionResult.error("user_memory_disabled", "用户已关闭记忆功能，无法更新记忆。");
        }
        Object rawId = arguments.get("memory_id");
        if (!(rawId instanceof String memoryId) || memoryId.isBlank()) {
            return ToolExecutionResult.error("memory_id_invalid", "必须提供有效的 memory_id。");
        }
        String content = arguments.get("content") instanceof String c ? c : null;
        String category = arguments.get("category") instanceof String cat ? cat : null;
        Boolean pinned = arguments.get("pinned") instanceof Boolean b ? b : null;
        try {
            UserMemoryResponse updated = memoryService.updateMemoryInContext(
                    context.ownerId(),
                    context.projectId(),
                    context.evalTrialId(),
                    memoryId.trim(),
                    content,
                    category,
                    pinned);
            return okResult("memory_updated", "已更新指定记忆。", toMemoryDataMap(updated));
        } catch (DomainException e) {
            return mapMemoryDomainError(e);
        } catch (Exception e) {
            return ToolExecutionResult.error("user_memory_unavailable", "记忆更新暂时不可用。");
        }
    }

    private ToolExecutionResult executeMemoryDelete(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (context.evalTrialId() == null && !memoryService.isMemoryEnabled(context.ownerId())) {
            return ToolExecutionResult.error("user_memory_disabled", "用户已关闭记忆功能，无法删除记忆。");
        }
        Object rawId = arguments.get("memory_id");
        if (!(rawId instanceof String memoryId) || memoryId.isBlank()) {
            return ToolExecutionResult.error("memory_id_invalid", "必须提供有效的 memory_id。");
        }
        try {
            memoryService.deleteMemoryInContext(
                    context.ownerId(), context.projectId(), context.evalTrialId(), memoryId.trim());
            return okResult(
                    "memory_deleted",
                    "已删除指定记忆。",
                    Map.of("memory_id", memoryId.trim(), "deleted", true));
        } catch (DomainException e) {
            return mapMemoryDomainError(e);
        } catch (Exception e) {
            return ToolExecutionResult.error("user_memory_unavailable", "记忆删除暂时不可用。");
        }
    }

    private static Map<String, Object> toMemoryDataMap(UserMemoryResponse memory) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", memory.id());
        data.put("content", memory.content());
        data.put("scope", memory.scope() != null ? memory.scope().value() : null);
        if (memory.projectId() != null) {
            data.put("project_id", memory.projectId());
        }
        if (memory.projectName() != null) {
            data.put("project_name", memory.projectName());
        }
        data.put("category", memory.category() != null ? memory.category().value() : null);
        data.put("pinned", memory.pinned());
        data.put("source", memory.source() != null ? memory.source().value() : null);
        data.put("created_at", memory.createdAt() != null ? memory.createdAt().toString() : null);
        data.put("updated_at", memory.updatedAt() != null ? memory.updatedAt().toString() : null);
        return data;
    }

    private static ToolExecutionResult mapMemoryDomainError(DomainException e) {
        return switch (e.getCode()) {
            case "user_memory_disabled" ->
                ToolExecutionResult.error("user_memory_disabled", "用户已关闭记忆功能，未执行该操作。");
            case "user_memory_limit_reached" ->
                ToolExecutionResult.error(
                        "user_memory_limit_reached",
                        "用户的记忆数量已达上限（500 条），请提示用户在个人设置中清理后再保存。");
            case "memory_pinned_limit_reached" ->
                ToolExecutionResult.error(
                        "memory_pinned_limit_reached",
                        "当前作用域常驻记忆数量已达上限（20 条），可先取消置顶或以 pinned=false 保存。");
            case "user_memory_content_invalid" ->
                ToolExecutionResult.error(
                        "user_memory_content_invalid",
                        "记忆内容不合法，需为 1 到 500 个字符且不能包含非法控制字符。");
            case "user_memory_not_found" ->
                ToolExecutionResult.error("user_memory_not_found", "未找到对应的记忆条目或无权访问。");
            case "project_not_found" ->
                ToolExecutionResult.error("project_not_found", "当前项目不存在或已删除。");
            case "memory_scope_invalid", "memory_category_invalid", "memory_update_empty" ->
                ToolExecutionResult.error(e.getCode(), "记忆参数不合法，请检查 scope、category 或更新字段。");
            default -> ToolExecutionResult.error("user_memory_unavailable", "记忆服务暂时不可用。");
        };
    }

    private ToolExecutionResult executeListSessionFiles(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (context.chatSessionId() == null || context.chatSessionId().isBlank()) {
            return ToolExecutionResult.error("session_file_unavailable", "当前会话上下文不可用。");
        }
        try {
            int limit = parseBoundedInt(arguments.get("limit"), 50, 1, 100);
            Object rawAfterFileId = arguments.get("after_file_id");
            if (rawAfterFileId != null && !(rawAfterFileId instanceof String)) {
                return ToolExecutionResult.error(
                        "session_file_cursor_invalid", "after_file_id 必须是字符串。");
            }
            String afterFileId = rawAfterFileId instanceof String s ? s : null;
            SessionFileListResponse page = sessionFileService.list(
                    context.chatSessionId(), context.ownerId(), afterFileId, limit);
            List<Map<String, Object>> items = page.items().stream().map(BuiltinToolExecutor::sessionFileToMap).toList();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("items", items);
            data.put("next_after_file_id", page.nextAfterFileId());
            return okResult("session_files_listed", "已列出当前会话文件。", data);
        } catch (DomainException e) {
            return ToolExecutionResult.error(e.getCode(), "文件分页参数不合法或会话文件不可用。");
        } catch (IllegalArgumentException e) {
            return ToolExecutionResult.error("session_file_cursor_invalid", "文件分页参数不合法。");
        } catch (Exception e) {
            return ToolExecutionResult.error("session_file_unavailable", "会话文件暂时不可用。");
        }
    }

    private ToolExecutionResult executeReadSessionFile(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (context.chatSessionId() == null || context.chatSessionId().isBlank()) {
            return ToolExecutionResult.error("session_file_unavailable", "当前会话上下文不可用。");
        }
        Object rawFileId = arguments.get("file_id");
        if (!(rawFileId instanceof String fileId) || fileId.isBlank()) {
            return ToolExecutionResult.error("session_file_read_failed", "会话文件读取失败。");
        }
        try {
            int offset = parseNonNegativeInt(arguments.get("offset"), 0);
            int limitBytes = parseBoundedInt(
                    arguments.get("limit_bytes"),
                    SessionFileService.MAX_TEXT_READ_LIMIT,
                    1,
                    SessionFileService.MAX_TEXT_READ_LIMIT);
            SessionFileContentResponse res = sessionFileService.readText(
                    context.chatSessionId(),
                    context.ownerId(),
                    fileId,
                    offset,
                    limitBytes);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("file", sessionFileToMap(res.file()));
            data.put("source_kind", res.sourceKind());
            data.put("offset", res.offset());
            data.put("next_offset", res.nextOffset());
            data.put("content", res.content());
            data.put("eof", res.eof());
            data.put("truncated", res.truncated());
            return okResult("session_file_read", "已读取当前会话文件。", data);
        } catch (DomainException e) {
            return ToolExecutionResult.error(e.getCode(), sessionFileReadErrorMessage(e.getCode()));
        } catch (IllegalArgumentException e) {
            return ToolExecutionResult.error("session_file_read_failed", "会话文件读取失败。");
        } catch (Exception e) {
            return ToolExecutionResult.error("session_file_unavailable", "会话文件暂时不可用。");
        }
    }

    private ToolExecutionResult executeKnowledgeSearch(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        return knowledgeSearchHook.search(context, arguments);
    }

    private ToolExecutionResult executeSearchSessionHistory(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (context.chatSessionId() == null || context.chatSessionId().isBlank()) {
            return ToolExecutionResult.error("session_history_unavailable", "当前会话上下文不可用。");
        }
        Object rawQuery = arguments.get("query");
        if (rawQuery != null && !(rawQuery instanceof String)) {
            return ToolExecutionResult.error("session_history_query_invalid", "query 必须是字符串。");
        }
        Object rawScope = arguments.get("scope");
        if (rawScope != null && !(rawScope instanceof String)) {
            return ToolExecutionResult.error("session_history_scope_invalid", "scope 必须是字符串。");
        }
        try {
            int limit = parseBoundedInt(
                    arguments.get("limit"),
                    toolProperties.effectiveHistorySearchDefaultLimit(),
                    1,
                    toolProperties.effectiveHistorySearchMaxLimit());
            Long startSeq = parseOptionalPositiveLong(arguments.get("start_seq"));
            Long endSeq = parseOptionalPositiveLong(arguments.get("end_seq"));
            Map<String, Object> data = sessionHistoryRecallPort.search(
                    context.chatSessionId(),
                    context.ownerId(),
                    rawQuery instanceof String q ? q : null,
                    rawScope instanceof String s ? s : "all",
                    limit,
                    startSeq,
                    endSeq);
            return okResult("session_history_searched", "已检索当前会话历史记录。", data);
        } catch (DomainException e) {
            return ToolExecutionResult.error(e.getCode(), sessionHistoryErrorMessage(e.getCode()));
        } catch (IllegalArgumentException e) {
            return ToolExecutionResult.error("session_history_limit_invalid", "检索数量限制或序号范围参数不合法。");
        } catch (Exception e) {
            return ToolExecutionResult.error("session_history_unavailable", "会话历史回查暂时不可用。");
        }
    }

    private ToolExecutionResult executeGetToolCallResult(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        ToolExecutionResult validationErr = validateGetToolCallResultArgs(context, arguments);
        if (validationErr != null) {
            return validationErr;
        }
        String toolCallId = (String) arguments.get("tool_call_id");
        boolean includeArguments = arguments.get("include_arguments") instanceof Boolean b ? b : true;
        String part = arguments.get("part") instanceof String p ? p : "result";
        String query = arguments.get("query") instanceof String q ? q : null;
        try {
            int offset = parseNonNegativeInt(arguments.get("offset"), 0);
            int length = parseBoundedInt(
                    arguments.get("length"),
                    toolProperties.effectiveToolCallResultDefaultLength(),
                    1,
                    toolProperties.effectiveToolCallResultMaxLength());
            Map<String, Object> data = sessionHistoryRecallPort.getToolCallResult(
                    context.chatSessionId(), context.ownerId(), toolCallId,
                    part, includeArguments, offset, length, query);
            return okResult("tool_call_result_loaded", "已读取历史工具调用原值。", data);
        } catch (DomainException e) {
            return ToolExecutionResult.error(e.getCode(), sessionHistoryErrorMessage(e.getCode()));
        } catch (IllegalArgumentException e) {
            return ToolExecutionResult.error("tool_call_offset_invalid", "分片读取偏移量或长度参数不合法。");
        } catch (Exception e) {
            return ToolExecutionResult.error("session_history_unavailable", "工具调用原值回查暂时不可用。");
        }
    }

    private static ToolExecutionResult validateGetToolCallResultArgs(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (context.chatSessionId() == null || context.chatSessionId().isBlank()) {
            return ToolExecutionResult.error("session_history_unavailable", "当前会话上下文不可用。");
        }
        if (!(arguments.get("tool_call_id") instanceof String toolCallId) || toolCallId.isBlank()) {
            return ToolExecutionResult.error("tool_call_id_invalid", "tool_call_id 不能为空。");
        }
        Object rawIncludeArgs = arguments.get("include_arguments");
        if (rawIncludeArgs != null && !(rawIncludeArgs instanceof Boolean)) {
            return ToolExecutionResult.error("tool_call_arguments_invalid", "include_arguments 必须是布尔值。");
        }
        Object rawPart = arguments.get("part");
        if (rawPart != null && !(rawPart instanceof String)) {
            return ToolExecutionResult.error("tool_call_part_invalid", "part 参数仅支持 result 或 arguments。");
        }
        Object rawQuery = arguments.get("query");
        if (rawQuery != null && !(rawQuery instanceof String)) {
            return ToolExecutionResult.error("tool_call_query_invalid", "query 必须是字符串。");
        }
        return null;
    }

    private static Long parseOptionalPositiveLong(Object raw) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Number num) || raw instanceof Double || raw instanceof Float) {
            throw new IllegalArgumentException("invalid_long");
        }
        long val = num.longValue();
        if (val < 1L) {
            throw new IllegalArgumentException("non_positive_long");
        }
        return val;
    }

    private static String sessionHistoryErrorMessage(String code) {
        return switch (code) {
            case "session_history_not_found" -> "当前会话不存在或无权访问。";
            case "session_history_scope_invalid" -> "scope 参数仅支持 all、tool_calls 或 messages。";
            case "session_history_seq_range_invalid" -> "start_seq 不能大于 end_seq，请检查序号范围参数。";
            case "tool_call_not_found" -> "当前会话中未找到指定的工具调用记录。";
            case "tool_call_part_invalid" -> "part 参数仅支持 result 或 arguments。";
            case "tool_call_offset_invalid" -> "读取偏移量超出结果总长度或参数不合法。";
            default -> "会话历史或工具记录回查失败。";
        };
    }

    private static Map<String, Object> sessionFileToMap(SessionFileResponse file) {
        if (file == null) {
            return Map.of();
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", file.id());
        map.put("session_id", file.sessionId());
        map.put("source", file.source());
        map.put("filename", file.filename());
        map.put("label", file.label());
        map.put("mime_type", file.mimeType());
        map.put("size_bytes", file.sizeBytes());
        map.put("extraction_status", file.extractionStatus());
        map.put("extracted_text_bytes", file.extractedTextBytes());
        map.put("extraction_error_code", file.extractionErrorCode());
        map.put("created_at", file.createdAt() != null ? file.createdAt().toString() : null);
        return map;
    }

    private static int parseBoundedInt(Object raw, int defaultVal, int min, int max) {
        if (raw == null) {
            return defaultVal;
        }
        if (!(raw instanceof Number num) || raw instanceof Double || raw instanceof Float) {
            throw new IllegalArgumentException("invalid_int");
        }
        int val = num.intValue();
        if (val < min || val > max) {
            throw new IllegalArgumentException("out_of_bounds");
        }
        return val;
    }

    private static int parseNonNegativeInt(Object raw, int defaultVal) {
        if (raw == null) {
            return defaultVal;
        }
        if (!(raw instanceof Number num) || raw instanceof Double || raw instanceof Float) {
            throw new IllegalArgumentException("invalid_int");
        }
        int val = num.intValue();
        if (val < 0) {
            throw new IllegalArgumentException("negative_int");
        }
        return val;
    }

    private static String sessionFileReadErrorMessage(String code) {
        return switch (code) {
            case "session_file_not_found" -> "指定会话文件不存在或当前无权访问。";
            case "session_file_text_unavailable" -> "该文件类型不支持文本分片读取，或文本尚未提取完成。";
            case "session_file_offset_invalid" -> "文件读取偏移量或分片大小不合法。";
            default -> "文件文本读取范围或内容不合法。";
        };
    }
}
