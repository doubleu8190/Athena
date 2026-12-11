package com.athena.tool.runtime;

import com.athena.file.model.FileModels.SessionFileContentResponse;
import com.athena.file.model.FileModels.SessionFileListResponse;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.file.service.SessionFileService;
import com.athena.memory.model.MemoryModels;
import com.athena.memory.model.MemoryModels.SaveMemoryOutcome;
import com.athena.memory.model.MemoryModels.SearchMemoriesOutcome;
import com.athena.memory.service.MemoryService;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.preference.service.PreferenceService;
import com.athena.preference.model.UserMemorySource;
import com.athena.run.service.SessionHistoryRecallService;
import com.athena.run.worker.RunExecutionOptions.RetrievalOptions;
import com.athena.web.DomainException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 内置工具执行分发器（支持 memory_save/search/update/delete、list_session_files、read_session_file 等）。
 */
@Component
public class BuiltinToolExecutor {

    public static final String SAVE_USER_MEMORY_TOOL_ID = "builtin_save_user_memory";
    public static final String MEMORY_SAVE_TOOL_ID = "builtin_memory_save";
    public static final String MEMORY_SEARCH_TOOL_ID = "builtin_memory_search";
    public static final String MEMORY_UPDATE_TOOL_ID = "builtin_memory_update";
    public static final String MEMORY_DELETE_TOOL_ID = "builtin_memory_delete";
    public static final String SESSION_FILE_LIST_TOOL_ID = "builtin_session_file_list";
    public static final String SESSION_FILE_READ_TOOL_ID = "builtin_session_file_read";
    public static final String KNOWLEDGE_SEARCH_TOOL_ID = "builtin_knowledge_search";
    public static final String SESSION_HISTORY_SEARCH_TOOL_ID = "builtin_session_history_search";
    public static final String TOOL_CALL_RESULT_GET_TOOL_ID = "builtin_tool_call_result_get";

    /**
     * 内置工具执行上下文（Run 归属人、会话 ID 与可选项目 ID / 知识库范围）。
     */
    public record BuiltinExecutionContext(
            String ownerId,
            String chatSessionId,
            String projectId,
            List<String> knowledgeBaseIds,
            String evalTrialId,
            RetrievalOptions retrieval) {

        public BuiltinExecutionContext(String ownerId, String chatSessionId, String projectId,
                List<String> knowledgeBaseIds, String evalTrialId) {
            this(ownerId, chatSessionId, projectId, knowledgeBaseIds, evalTrialId, RetrievalOptions.DEFAULT);
        }

        public BuiltinExecutionContext(String ownerId, String chatSessionId) {
            this(ownerId, chatSessionId, null, List.of(), null);
        }

        public BuiltinExecutionContext(
                String ownerId,
                String chatSessionId,
                String projectId,
                List<String> knowledgeBaseIds) {
            this(ownerId, chatSessionId, projectId, knowledgeBaseIds, null);
        }
    }

    /**
     * 统一工具执行结果结构。
     */
    public record BuiltinToolOutcome(
            String status, String code, String message, Map<String, Object> data) {

        public static BuiltinToolOutcome ok(
                String code, String message, Map<String, Object> data) {
            return new BuiltinToolOutcome("ok", code, message, data != null ? data : Map.of());
        }

        public static BuiltinToolOutcome error(String code, String message) {
            return new BuiltinToolOutcome("error", code, message, Map.of());
        }

        public static BuiltinToolOutcome error(
                String code, String message, Map<String, Object> data) {
            return new BuiltinToolOutcome("error", code, message, data != null ? data : Map.of());
        }
    }

    /**
     * 知识库检索扩展钩子（供 Milestone 4 接入 KnowledgeService 实现）。
     */
    @FunctionalInterface
    public interface KnowledgeSearchHook {
        BuiltinToolOutcome search(
                BuiltinExecutionContext context, Map<String, Object> arguments);
    }

    private final PreferenceService preferenceService;
    private final SessionFileService sessionFileService;
    private final KnowledgeSearchHook knowledgeSearchHook;
    private final SessionHistoryRecallService sessionHistoryRecallService;
    private final MemoryService memoryService;

    public BuiltinToolExecutor(
            PreferenceService preferenceService,
            SessionFileService sessionFileService,
            Optional<KnowledgeSearchHook> knowledgeSearchHook) {
        this(
                preferenceService,
                sessionFileService,
                knowledgeSearchHook != null ? knowledgeSearchHook.orElse(null) : null,
                null,
                null);
    }

    @Autowired
    public BuiltinToolExecutor(
            PreferenceService preferenceService,
            SessionFileService sessionFileService,
            Optional<KnowledgeSearchHook> knowledgeSearchHook,
            Optional<SessionHistoryRecallService> sessionHistoryRecallService,
            Optional<MemoryService> memoryService) {
        this(
                preferenceService,
                sessionFileService,
                knowledgeSearchHook != null ? knowledgeSearchHook.orElse(null) : null,
                sessionHistoryRecallService != null ? sessionHistoryRecallService.orElse(null) : null,
                memoryService != null ? memoryService.orElse(null) : null);
    }

    BuiltinToolExecutor(
            PreferenceService preferenceService,
            SessionFileService sessionFileService,
            KnowledgeSearchHook knowledgeSearchHook) {
        this(preferenceService, sessionFileService, knowledgeSearchHook, null, null);
    }

    BuiltinToolExecutor(
            PreferenceService preferenceService,
            SessionFileService sessionFileService,
            KnowledgeSearchHook knowledgeSearchHook,
            SessionHistoryRecallService sessionHistoryRecallService) {
        this(preferenceService, sessionFileService, knowledgeSearchHook, sessionHistoryRecallService, null);
    }

    BuiltinToolExecutor(
            PreferenceService preferenceService,
            SessionFileService sessionFileService,
            KnowledgeSearchHook knowledgeSearchHook,
            SessionHistoryRecallService sessionHistoryRecallService,
            MemoryService memoryService) {
        this.preferenceService = preferenceService;
        this.sessionFileService = sessionFileService;
        this.knowledgeSearchHook = knowledgeSearchHook;
        this.sessionHistoryRecallService = sessionHistoryRecallService;
        this.memoryService = memoryService;
    }

    /**
     * 按工具标识或模型名称分发执行内置工具（内置记忆与会话文件工具均免审批）。
     */
    public BuiltinToolOutcome execute(
            String toolIdentifier,
            BuiltinExecutionContext context,
            Map<String, Object> arguments) {
        if (context == null || context.ownerId() == null || context.ownerId().isBlank()) {
            return BuiltinToolOutcome.error("tool_context_invalid", "执行上下文缺少有效用户标识。");
        }
        Map<String, Object> safeArgs = arguments != null ? arguments : Map.of();
        String key = toolIdentifier != null ? toolIdentifier.trim() : "";

        return switch (key) {
            case MEMORY_SAVE_TOOL_ID, "memory_save", SAVE_USER_MEMORY_TOOL_ID, "save_user_memory" ->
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
            default -> BuiltinToolOutcome.error("tool_unavailable", "内置工具处理器不可用。");
        };
    }

    private BuiltinToolOutcome executeSaveUserMemory(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (memoryService == null && preferenceService == null) {
            return BuiltinToolOutcome.error("user_memory_unavailable", "记忆能力未启用。");
        }
        Object rawContent = arguments.get("content");
        if (!(rawContent instanceof String content)) {
            return BuiltinToolOutcome.error(
                    "user_memory_content_invalid",
                    "记忆内容不合法，需为 1 到 500 个字符且不能包含非法控制字符。");
        }
        String scope = arguments.get("scope") instanceof String s ? s : "personal";
        String category = arguments.get("category") instanceof String c ? c : "fact";
        Boolean pinned = arguments.get("pinned") instanceof Boolean b ? b : Boolean.FALSE;

        if ("project".equalsIgnoreCase(scope.trim())
                && (context.projectId() == null || context.projectId().isBlank())) {
            return BuiltinToolOutcome.error(
                    "memory_project_unavailable",
                    "当前会话未绑定项目，无法保存项目级记忆；若需跨会话记住请使用 scope=personal。");
        }

        try {
            if (memoryService != null) {
                SaveMemoryOutcome outcome =
                        memoryService.saveMemory(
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
                String msg =
                        outcome.status() == MemoryModels.SaveMemoryStatus.UNCHANGED
                                ? "相同内容的记忆已存在，未重复创建。"
                                : "已保存用户的长期记忆。";
                return BuiltinToolOutcome.ok("user_memory_saved", msg, data);
            }
            UserMemoryResponse memory =
                    preferenceService.createMemory(
                            context.ownerId(), content, UserMemorySource.CHAT_EXPLICIT);
            Map<String, Object> data = toMemoryDataMap(memory);
            return BuiltinToolOutcome.ok("user_memory_saved", "已保存用户的显式备忘记忆。", data);
        } catch (DomainException e) {
            return mapMemoryDomainError(e);
        } catch (Exception e) {
            return BuiltinToolOutcome.error(
                    "user_memory_unavailable", "记忆服务暂时不可用，未保存该条记忆。");
        }
    }

    private BuiltinToolOutcome executeMemorySearch(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (memoryService == null) {
            return BuiltinToolOutcome.error("user_memory_unavailable", "记忆检索能力未启用。");
        }
        Object rawQuery = arguments.get("query");
        if (!(rawQuery instanceof String query) || query.isBlank()) {
            return BuiltinToolOutcome.error("memory_query_invalid", "检索关键词不能为空。");
        }
        String scope = arguments.get("scope") instanceof String s ? s : "all";
        String category = arguments.get("category") instanceof String c ? c : null;
        int limit = MemoryModels.DEFAULT_TOOL_SEARCH_LIMIT;
        if (arguments.get("limit") instanceof Number num) {
            limit = Math.max(1, Math.min(MemoryModels.MAX_TOOL_SEARCH_LIMIT, num.intValue()));
        }
        try {
            SearchMemoriesOutcome outcome =
                    memoryService.searchMemories(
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
            return BuiltinToolOutcome.ok("memory_search_completed", "已完成记忆检索。", data);
        } catch (DomainException e) {
            return mapMemoryDomainError(e);
        } catch (Exception e) {
            return BuiltinToolOutcome.error("user_memory_unavailable", "记忆检索服务暂时不可用。");
        }
    }

    private BuiltinToolOutcome executeMemoryUpdate(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (memoryService == null) {
            return BuiltinToolOutcome.error("user_memory_unavailable", "记忆更新能力未启用。");
        }
        if (context.evalTrialId() == null && !memoryService.isMemoryEnabled(context.ownerId())) {
            return BuiltinToolOutcome.error("user_memory_disabled", "用户已关闭记忆功能，无法更新记忆。");
        }
        Object rawId = arguments.get("memory_id");
        if (!(rawId instanceof String memoryId) || memoryId.isBlank()) {
            return BuiltinToolOutcome.error("memory_id_invalid", "必须提供有效的 memory_id。");
        }
        String content = arguments.get("content") instanceof String c ? c : null;
        String category = arguments.get("category") instanceof String cat ? cat : null;
        Boolean pinned = arguments.get("pinned") instanceof Boolean b ? b : null;
        try {
            UserMemoryResponse updated =
                    memoryService.updateMemoryInContext(
                            context.ownerId(),
                            context.projectId(),
                            context.evalTrialId(),
                            memoryId.trim(),
                            content,
                            category,
                            pinned);
            return BuiltinToolOutcome.ok("memory_updated", "已更新指定记忆。", toMemoryDataMap(updated));
        } catch (DomainException e) {
            return mapMemoryDomainError(e);
        } catch (Exception e) {
            return BuiltinToolOutcome.error("user_memory_unavailable", "记忆更新暂时不可用。");
        }
    }

    private BuiltinToolOutcome executeMemoryDelete(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (memoryService == null) {
            return BuiltinToolOutcome.error("user_memory_unavailable", "记忆删除能力未启用。");
        }
        if (context.evalTrialId() == null && !memoryService.isMemoryEnabled(context.ownerId())) {
            return BuiltinToolOutcome.error("user_memory_disabled", "用户已关闭记忆功能，无法删除记忆。");
        }
        Object rawId = arguments.get("memory_id");
        if (!(rawId instanceof String memoryId) || memoryId.isBlank()) {
            return BuiltinToolOutcome.error("memory_id_invalid", "必须提供有效的 memory_id。");
        }
        try {
            memoryService.deleteMemoryInContext(
                    context.ownerId(), context.projectId(), context.evalTrialId(), memoryId.trim());
            return BuiltinToolOutcome.ok(
                    "memory_deleted",
                    "已删除指定记忆。",
                    Map.of("memory_id", memoryId.trim(), "deleted", true));
        } catch (DomainException e) {
            return mapMemoryDomainError(e);
        } catch (Exception e) {
            return BuiltinToolOutcome.error("user_memory_unavailable", "记忆删除暂时不可用。");
        }
    }

    private static Map<String, Object> toMemoryDataMap(UserMemoryResponse memory) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", memory.id());
        data.put("content", memory.content());
        data.put("scope", memory.scope());
        if (memory.projectId() != null) {
            data.put("project_id", memory.projectId());
        }
        if (memory.projectName() != null) {
            data.put("project_name", memory.projectName());
        }
        data.put("category", memory.category());
        data.put("pinned", memory.pinned());
        data.put("source", memory.source() != null ? memory.source().value() : null);
        data.put("created_at", memory.createdAt() != null ? memory.createdAt().toString() : null);
        data.put("updated_at", memory.updatedAt() != null ? memory.updatedAt().toString() : null);
        return data;
    }

    private static BuiltinToolOutcome mapMemoryDomainError(DomainException e) {
        return switch (e.getCode()) {
            case "user_memory_disabled" ->
                    BuiltinToolOutcome.error("user_memory_disabled", "用户已关闭记忆功能，未执行该操作。");
            case "user_memory_limit_reached" ->
                    BuiltinToolOutcome.error(
                            "user_memory_limit_reached",
                            "用户的记忆数量已达上限（500 条），请提示用户在个人设置中清理后再保存。");
            case "memory_pinned_limit_reached" ->
                    BuiltinToolOutcome.error(
                            "memory_pinned_limit_reached",
                            "当前作用域常驻记忆数量已达上限（20 条），可先取消置顶或以 pinned=false 保存。");
            case "user_memory_content_invalid" ->
                    BuiltinToolOutcome.error(
                            "user_memory_content_invalid",
                            "记忆内容不合法，需为 1 到 500 个字符且不能包含非法控制字符。");
            case "user_memory_not_found" ->
                    BuiltinToolOutcome.error("user_memory_not_found", "未找到对应的记忆条目或无权访问。");
            case "project_not_found" ->
                    BuiltinToolOutcome.error("project_not_found", "当前项目不存在或已删除。");
            case "memory_scope_invalid", "memory_category_invalid", "memory_update_empty" ->
                    BuiltinToolOutcome.error(e.getCode(), "记忆参数不合法，请检查 scope、category 或更新字段。");
            default -> BuiltinToolOutcome.error("user_memory_unavailable", "记忆服务暂时不可用。");
        };
    }

    private BuiltinToolOutcome executeListSessionFiles(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (sessionFileService == null) {
            return BuiltinToolOutcome.error("file_tool_unavailable", "会话文件能力未启用。");
        }
        if (context.chatSessionId() == null || context.chatSessionId().isBlank()) {
            return BuiltinToolOutcome.error("session_file_unavailable", "当前会话上下文不可用。");
        }
        try {
            int limit = parseBoundedInt(arguments.get("limit"), 50, 1, 100);
            Object rawAfterFileId = arguments.get("after_file_id");
            if (rawAfterFileId != null && !(rawAfterFileId instanceof String)) {
                return BuiltinToolOutcome.error(
                        "session_file_cursor_invalid", "after_file_id 必须是字符串。");
            }
            String afterFileId = rawAfterFileId instanceof String s ? s : null;
            SessionFileListResponse page =
                    sessionFileService.list(
                            context.chatSessionId(), context.ownerId(), afterFileId, limit);
            List<Map<String, Object>> items =
                    page.items().stream().map(BuiltinToolExecutor::sessionFileToMap).toList();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("items", items);
            data.put("next_after_file_id", page.nextAfterFileId());
            return BuiltinToolOutcome.ok("session_files_listed", "已列出当前会话文件。", data);
        } catch (DomainException e) {
            return BuiltinToolOutcome.error(e.getCode(), "文件分页参数不合法或会话文件不可用。");
        } catch (IllegalArgumentException e) {
            return BuiltinToolOutcome.error("session_file_cursor_invalid", "文件分页参数不合法。");
        } catch (Exception e) {
            return BuiltinToolOutcome.error("session_file_unavailable", "会话文件暂时不可用。");
        }
    }

    private BuiltinToolOutcome executeReadSessionFile(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (sessionFileService == null) {
            return BuiltinToolOutcome.error("file_tool_unavailable", "会话文件能力未启用。");
        }
        if (context.chatSessionId() == null || context.chatSessionId().isBlank()) {
            return BuiltinToolOutcome.error("session_file_unavailable", "当前会话上下文不可用。");
        }
        Object rawFileId = arguments.get("file_id");
        if (!(rawFileId instanceof String fileId) || fileId.isBlank()) {
            return BuiltinToolOutcome.error("session_file_read_failed", "会话文件读取失败。");
        }
        try {
            int offset = parseNonNegativeInt(arguments.get("offset"), 0);
            int limitBytes =
                    parseBoundedInt(
                            arguments.get("limit_bytes"),
                            SessionFileService.MAX_TEXT_READ_LIMIT,
                            1,
                            SessionFileService.MAX_TEXT_READ_LIMIT);
            SessionFileContentResponse res =
                    sessionFileService.readText(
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
            return BuiltinToolOutcome.ok("session_file_read", "已读取当前会话文件。", data);
        } catch (DomainException e) {
            return BuiltinToolOutcome.error(e.getCode(), sessionFileReadErrorMessage(e.getCode()));
        } catch (IllegalArgumentException e) {
            return BuiltinToolOutcome.error("session_file_read_failed", "会话文件读取失败。");
        } catch (Exception e) {
            return BuiltinToolOutcome.error("session_file_unavailable", "会话文件暂时不可用。");
        }
    }

    private BuiltinToolOutcome executeKnowledgeSearch(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (knowledgeSearchHook == null) {
            return BuiltinToolOutcome.error("knowledge_unavailable", "知识库检索服务当前不可用。");
        }
        return knowledgeSearchHook.search(context, arguments);
    }

    private BuiltinToolOutcome executeSearchSessionHistory(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (sessionHistoryRecallService == null) {
            return BuiltinToolOutcome.error("session_history_unavailable", "会话历史回查服务未启用。");
        }
        if (context.chatSessionId() == null || context.chatSessionId().isBlank()) {
            return BuiltinToolOutcome.error("session_history_unavailable", "当前会话上下文不可用。");
        }
        Object rawQuery = arguments.get("query");
        if (rawQuery != null && !(rawQuery instanceof String)) {
            return BuiltinToolOutcome.error("session_history_query_invalid", "query 必须是字符串。");
        }
        Object rawScope = arguments.get("scope");
        if (rawScope != null && !(rawScope instanceof String)) {
            return BuiltinToolOutcome.error("session_history_scope_invalid", "scope 必须是字符串。");
        }
        try {
            int limit =
                    parseBoundedInt(
                            arguments.get("limit"),
                            SessionHistoryRecallService.DEFAULT_SEARCH_LIMIT,
                            1,
                            SessionHistoryRecallService.MAX_SEARCH_LIMIT);
            Map<String, Object> data =
                    sessionHistoryRecallService.search(
                            context.chatSessionId(),
                            context.ownerId(),
                            rawQuery instanceof String q ? q : null,
                            rawScope instanceof String s ? s : "all",
                            limit);
            return BuiltinToolOutcome.ok("session_history_searched", "已检索当前会话历史记录。", data);
        } catch (DomainException e) {
            return BuiltinToolOutcome.error(e.getCode(), sessionHistoryErrorMessage(e.getCode()));
        } catch (IllegalArgumentException e) {
            return BuiltinToolOutcome.error("session_history_limit_invalid", "检索数量限制参数不合法。");
        } catch (Exception e) {
            return BuiltinToolOutcome.error("session_history_unavailable", "会话历史回查暂时不可用。");
        }
    }

    private BuiltinToolOutcome executeGetToolCallResult(
            BuiltinExecutionContext context, Map<String, Object> arguments) {
        if (sessionHistoryRecallService == null) {
            return BuiltinToolOutcome.error("session_history_unavailable", "工具调用原值回查服务未启用。");
        }
        if (context.chatSessionId() == null || context.chatSessionId().isBlank()) {
            return BuiltinToolOutcome.error("session_history_unavailable", "当前会话上下文不可用。");
        }
        Object rawToolCallId = arguments.get("tool_call_id");
        if (!(rawToolCallId instanceof String toolCallId) || toolCallId.isBlank()) {
            return BuiltinToolOutcome.error("tool_call_id_invalid", "tool_call_id 不能为空。");
        }
        Object rawIncludeArgs = arguments.get("include_arguments");
        if (rawIncludeArgs != null && !(rawIncludeArgs instanceof Boolean)) {
            return BuiltinToolOutcome.error(
                    "tool_call_arguments_invalid", "include_arguments 必须是布尔值。");
        }
        Object rawPart = arguments.get("part");
        if (rawPart != null && !(rawPart instanceof String)) {
            return BuiltinToolOutcome.error(
                    "tool_call_part_invalid", "part 参数仅支持 result 或 arguments。");
        }
        boolean includeArguments =
                rawIncludeArgs instanceof Boolean b ? b : true;
        String part = rawPart instanceof String p ? p : "result";
        try {
            int offset = parseNonNegativeInt(arguments.get("offset"), 0);
            int length =
                    parseBoundedInt(
                            arguments.get("length"),
                            SessionHistoryRecallService.DEFAULT_RESULT_LENGTH,
                            1,
                            SessionHistoryRecallService.MAX_RESULT_LENGTH);
            Map<String, Object> data =
                    sessionHistoryRecallService.getToolCallResult(
                            context.chatSessionId(),
                            context.ownerId(),
                            toolCallId,
                            part,
                            includeArguments,
                            offset,
                            length);
            return BuiltinToolOutcome.ok("tool_call_result_loaded", "已读取历史工具调用原值。", data);
        } catch (DomainException e) {
            return BuiltinToolOutcome.error(e.getCode(), sessionHistoryErrorMessage(e.getCode()));
        } catch (IllegalArgumentException e) {
            return BuiltinToolOutcome.error("tool_call_offset_invalid", "分片读取偏移量或长度参数不合法。");
        } catch (Exception e) {
            return BuiltinToolOutcome.error("session_history_unavailable", "工具调用原值回查暂时不可用。");
        }
    }

    private static String sessionHistoryErrorMessage(String code) {
        return switch (code) {
            case "session_history_not_found" -> "当前会话不存在或无权访问。";
            case "session_history_scope_invalid" -> "scope 参数仅支持 all、tool_calls 或 messages。";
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
