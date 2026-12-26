package com.athena.tool.runtime.builtin;

import static com.athena.tool.runtime.BuiltinToolExecutor.SESSION_HISTORY_SEARCH_TOOL_ID;
import static com.athena.tool.runtime.BuiltinToolExecutor.TOOL_CALL_RESULT_GET_TOOL_ID;
import static com.athena.tool.runtime.BuiltinToolExecutor.okResult;
import static com.athena.tool.runtime.builtin.BuiltinToolArgumentSupport.isBlank;
import static com.athena.tool.runtime.builtin.BuiltinToolArgumentSupport.optionalBoolean;
import static com.athena.tool.runtime.builtin.BuiltinToolArgumentSupport.optionalString;
import static com.athena.tool.runtime.builtin.BuiltinToolArgumentSupport.parseBoundedInt;
import static com.athena.tool.runtime.builtin.BuiltinToolArgumentSupport.parseBoundedLong;

import com.athena.config.properties.ToolProperties;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.tool.runtime.SessionHistoryRecallPort;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.web.DomainException;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class SessionRecallBuiltinToolHandler implements BuiltinToolHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(SessionRecallBuiltinToolHandler.class);

    private static final String ERROR_SESSION_HISTORY_UNAVAILABLE = "session_history_unavailable";
    private static final String ERROR_SESSION_HISTORY_QUERY_INVALID = "session_history_query_invalid";
    private static final String ERROR_SESSION_HISTORY_SCOPE_INVALID = "session_history_scope_invalid";
    private static final String ERROR_SESSION_HISTORY_LIMIT_INVALID = "session_history_limit_invalid";
    private static final String ERROR_TOOL_CALL_ID_INVALID = "tool_call_id_invalid";
    private static final String ERROR_TOOL_CALL_ARGUMENTS_INVALID = "tool_call_arguments_invalid";
    private static final String ERROR_TOOL_CALL_PART_INVALID = "tool_call_part_invalid";
    private static final String ERROR_TOOL_CALL_QUERY_INVALID = "tool_call_query_invalid";
    private static final String ERROR_TOOL_CALL_OFFSET_INVALID = "tool_call_offset_invalid";

    private static final Set<String> SUPPORTED_IDENTIFIERS = Set.of(
            SESSION_HISTORY_SEARCH_TOOL_ID, "search_session_history",
            TOOL_CALL_RESULT_GET_TOOL_ID, "get_tool_call_result");

    private final SessionHistoryRecallPort sessionHistoryRecallPort;
    private final ToolProperties toolProperties;

    @Autowired
    public SessionRecallBuiltinToolHandler(
            SessionHistoryRecallPort sessionHistoryRecallPort,
            ToolProperties toolProperties) {
        this.sessionHistoryRecallPort = sessionHistoryRecallPort;
        this.toolProperties = toolProperties != null ? toolProperties : ToolProperties.defaults();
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
            case SESSION_HISTORY_SEARCH_TOOL_ID, "search_session_history" ->
                executeSearchSessionHistory(context, arguments);
            case TOOL_CALL_RESULT_GET_TOOL_ID, "get_tool_call_result" ->
                executeGetToolCallResult(context, arguments);
            default -> throw new IllegalArgumentException("Unsupported session recall tool identifier: " + toolIdentifier);
        };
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
}
