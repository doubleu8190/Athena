package com.athena.tool.runtime;

import com.athena.file.model.FileModels.SessionFileContentResponse;
import com.athena.file.model.FileModels.SessionFileListResponse;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.file.service.SessionFileService;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.preference.service.PreferenceService;
import com.athena.preference.model.UserMemorySource;
import com.athena.run.service.SessionHistoryRecallService;
import com.athena.web.DomainException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 内置工具执行分发器（支持 save_user_memory、list_session_files、read_session_file，并预留知识库检索扩展钩子）。
 */
@Component
public class BuiltinToolExecutor {

    public static final String SAVE_USER_MEMORY_TOOL_ID = "builtin_save_user_memory";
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
            List<String> knowledgeBaseIds) {

        public BuiltinExecutionContext(String ownerId, String chatSessionId) {
            this(ownerId, chatSessionId, null, List.of());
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

    public BuiltinToolExecutor(
            PreferenceService preferenceService,
            SessionFileService sessionFileService,
            Optional<KnowledgeSearchHook> knowledgeSearchHook) {
        this(
                preferenceService,
                sessionFileService,
                knowledgeSearchHook != null ? knowledgeSearchHook.orElse(null) : null,
                null);
    }

    @Autowired
    public BuiltinToolExecutor(
            PreferenceService preferenceService,
            SessionFileService sessionFileService,
            Optional<KnowledgeSearchHook> knowledgeSearchHook,
            Optional<SessionHistoryRecallService> sessionHistoryRecallService) {
        this(
                preferenceService,
                sessionFileService,
                knowledgeSearchHook != null ? knowledgeSearchHook.orElse(null) : null,
                sessionHistoryRecallService != null ? sessionHistoryRecallService.orElse(null) : null);
    }

    BuiltinToolExecutor(
            PreferenceService preferenceService,
            SessionFileService sessionFileService,
            KnowledgeSearchHook knowledgeSearchHook) {
        this(preferenceService, sessionFileService, knowledgeSearchHook, null);
    }

    BuiltinToolExecutor(
            PreferenceService preferenceService,
            SessionFileService sessionFileService,
            KnowledgeSearchHook knowledgeSearchHook,
            SessionHistoryRecallService sessionHistoryRecallService) {
        this.preferenceService = preferenceService;
        this.sessionFileService = sessionFileService;
        this.knowledgeSearchHook = knowledgeSearchHook;
        this.sessionHistoryRecallService = sessionHistoryRecallService;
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
            case SAVE_USER_MEMORY_TOOL_ID, "save_user_memory" ->
                    executeSaveUserMemory(context, safeArgs);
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
        if (preferenceService == null) {
            return BuiltinToolOutcome.error("user_memory_unavailable", "显式记忆能力未启用。");
        }
        Object rawContent = arguments.get("content");
        if (!(rawContent instanceof String content)) {
            return BuiltinToolOutcome.error(
                    "user_memory_content_invalid",
                    "记忆内容不合法，需为 1 到 500 个字符且不能包含非法控制字符。");
        }
        try {
            UserMemoryResponse memory =
                    preferenceService.createMemory(
                            context.ownerId(), content, UserMemorySource.CHAT_EXPLICIT);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("id", memory.id());
            data.put("content", memory.content());
            data.put("source", memory.source().value());
            data.put("created_at", memory.createdAt() != null ? memory.createdAt().toString() : null);
            data.put("updated_at", memory.updatedAt() != null ? memory.updatedAt().toString() : null);
            return BuiltinToolOutcome.ok("user_memory_saved", "已保存用户的显式备忘记忆。", data);
        } catch (DomainException e) {
            return switch (e.getCode()) {
                case "user_memory_disabled" ->
                        BuiltinToolOutcome.error(
                                "user_memory_disabled", "用户已关闭显式记忆功能，未保存该条记忆。");
                case "user_memory_limit_reached" ->
                        BuiltinToolOutcome.error(
                                "user_memory_limit_reached",
                                "用户的显式记忆数量已达上限，请提示用户在个人设置中清理后再保存。");
                case "user_memory_content_invalid" ->
                        BuiltinToolOutcome.error(
                                "user_memory_content_invalid",
                                "记忆内容不合法，需为 1 到 500 个字符且不能包含非法控制字符。");
                default ->
                        BuiltinToolOutcome.error(
                                "user_memory_unavailable", "显式记忆暂时不可用，未保存该条记忆。");
            };
        } catch (Exception e) {
            return BuiltinToolOutcome.error(
                    "user_memory_unavailable", "显式记忆暂时不可用，未保存该条记忆。");
        }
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
