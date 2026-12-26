package com.athena.tool.runtime.builtin;

import static com.athena.tool.runtime.BuiltinToolExecutor.SESSION_FILE_LIST_TOOL_ID;
import static com.athena.tool.runtime.BuiltinToolExecutor.SESSION_FILE_READ_TOOL_ID;
import static com.athena.tool.runtime.BuiltinToolExecutor.okResult;
import static com.athena.tool.runtime.builtin.BuiltinToolArgumentSupport.isBlank;
import static com.athena.tool.runtime.builtin.BuiltinToolArgumentSupport.optionalString;
import static com.athena.tool.runtime.builtin.BuiltinToolArgumentSupport.parseBoundedInt;

import com.athena.file.model.FileModels.SessionFileContentResponse;
import com.athena.file.model.FileModels.SessionFileListResponse;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.file.service.SessionFileService;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.web.DomainException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class SessionFileBuiltinToolHandler implements BuiltinToolHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(SessionFileBuiltinToolHandler.class);
    private static final int DEFAULT_SESSION_FILE_LIST_LIMIT = 50;
    private static final int MAX_SESSION_FILE_LIST_LIMIT = 100;

    private static final String ERROR_SESSION_FILE_UNAVAILABLE = "session_file_unavailable";
    private static final String ERROR_SESSION_FILE_CURSOR_INVALID = "session_file_cursor_invalid";
    private static final String ERROR_SESSION_FILE_READ_FAILED = "session_file_read_failed";

    private static final Set<String> SUPPORTED_IDENTIFIERS = Set.of(
            SESSION_FILE_LIST_TOOL_ID, "list_session_files",
            SESSION_FILE_READ_TOOL_ID, "read_session_file");

    private final SessionFileService sessionFileService;

    @Autowired
    public SessionFileBuiltinToolHandler(SessionFileService sessionFileService) {
        this.sessionFileService = sessionFileService;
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
            case SESSION_FILE_LIST_TOOL_ID, "list_session_files" ->
                executeListSessionFiles(context, arguments);
            case SESSION_FILE_READ_TOOL_ID, "read_session_file" ->
                executeReadSessionFile(context, arguments);
            default -> throw new IllegalArgumentException("Unsupported session file tool identifier: " + toolIdentifier);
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
                    .map(SessionFileBuiltinToolHandler::sessionFileToMap)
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

    private static String sessionFileReadErrorMessage(String code) {
        return switch (code) {
            case "session_file_not_found" -> "指定会话文件不存在或当前无权访问。";
            case "session_file_text_unavailable" -> "该文件类型不支持文本分片读取，或文本尚未提取完成。";
            case "session_file_offset_invalid" -> "文件读取偏移量或分片大小不合法。";
            default -> "文件文本读取范围或内容不合法。";
        };
    }
}
