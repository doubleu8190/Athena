package com.athena.tool.runtime;

import com.athena.config.properties.ToolProperties;
import com.athena.file.service.SessionFileService;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptTarget;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.tool.runtime.ToolArgumentsValidator.ValidationResult;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 内置核心工具提供者（记忆管理、会话文件、企业知识库检索、会话历史回查）。
 */
@Component
public class BuiltinCoreToolProvider implements ToolProvider {

        private static final Map<String, Object> SCHEMA_MEMORY_SAVE = Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                        "content",
                                        Map.of(
                                                        "type",
                                                        "string",
                                                        "minLength",
                                                        1,
                                                        "maxLength",
                                                        500,
                                                        "description",
                                                        "要记住的简洁事实、偏好、决策或工作经历"),
                                        "scope",
                                        Map.of(
                                                        "type",
                                                        "string",
                                                        "enum",
                                                        List.of("personal", "project"),
                                                        "description",
                                                        "作用域：personal 为跨会话个人记忆，project 为当前项目专属记忆"),
                                        "category",
                                        Map.of(
                                                        "type",
                                                        "string",
                                                        "enum",
                                                        List.of("preference", "fact", "decision", "experience"),
                                                        "description",
                                                        "记忆分类"),
                                        "pinned",
                                        Map.of(
                                                        "type",
                                                        "boolean",
                                                        "description",
                                                        "是否设为每轮自动注入的常驻记忆（仅限稳定核心偏好或关键约束）")),
                        "required",
                        List.of("content"),
                        "additionalProperties",
                        false);

        private static final Map<String, Object> SCHEMA_MEMORY_SEARCH = Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                        "query",
                                        Map.of(
                                                        "type",
                                                        "string",
                                                        "minLength",
                                                        1,
                                                        "maxLength",
                                                        300,
                                                        "description",
                                                        "检索问题或关键词"),
                                        "scope",
                                        Map.of(
                                                        "type",
                                                        "string",
                                                        "enum",
                                                        List.of("all", "personal", "project"),
                                                        "description",
                                                        "检索作用域，默认 all"),
                                        "category",
                                        Map.of(
                                                        "type",
                                                        "string",
                                                        "enum",
                                                        List.of("preference", "fact", "decision", "experience"),
                                                        "description",
                                                        "可选分类过滤"),
                                        "limit",
                                        Map.of(
                                                        "type",
                                                        "integer",
                                                        "minimum",
                                                        1,
                                                        "maximum",
                                                        20,
                                                        "description",
                                                        "返回条数上限，默认 8")),
                        "required",
                        List.of("query"),
                        "additionalProperties",
                        false);

        private static final Map<String, Object> SCHEMA_MEMORY_UPDATE = Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                        "memory_id",
                                        Map.of(
                                                        "type",
                                                        "string",
                                                        "minLength",
                                                        1,
                                                        "maxLength",
                                                        64,
                                                        "description",
                                                        "要更新的记忆 ID（如 umem_xxx）"),
                                        "content",
                                        Map.of(
                                                        "type",
                                                        "string",
                                                        "minLength",
                                                        1,
                                                        "maxLength",
                                                        500,
                                                        "description",
                                                        "更新后的记忆正文"),
                                        "category",
                                        Map.of(
                                                        "type",
                                                        "string",
                                                        "enum",
                                                        List.of("preference", "fact", "decision", "experience"),
                                                        "description",
                                                        "更新后的分类"),
                                        "pinned",
                                        Map.of(
                                                        "type",
                                                        "boolean",
                                                        "description",
                                                        "是否常驻")),
                        "required",
                        List.of("memory_id"),
                        "additionalProperties",
                        false);

        private static final Map<String, Object> SCHEMA_MEMORY_DELETE = Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                        "memory_id",
                                        Map.of(
                                                        "type",
                                                        "string",
                                                        "minLength",
                                                        1,
                                                        "maxLength",
                                                        64,
                                                        "description",
                                                        "要删除的记忆 ID（如 umem_xxx）"),
                                        "reason",
                                        Map.of(
                                                        "type",
                                                        "string",
                                                        "minLength",
                                                        1,
                                                        "maxLength",
                                                        200,
                                                        "description",
                                                        "向用户展示的删除原因说明")),
                        "required",
                        List.of("memory_id", "reason"),
                        "additionalProperties",
                        false);

        private static final Map<String, Object> SCHEMA_LIST_SESSION_FILES = Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                        "limit",
                                        Map.of(
                                                        "type",
                                                        "integer",
                                                        "minimum",
                                                        1,
                                                        "maximum",
                                                        100,
                                                        "description",
                                                        "每页返回文件数量上限（1-100）"),
                                        "after_file_id",
                                        Map.of(
                                                        "type",
                                                        "string",
                                                        "minLength",
                                                        1,
                                                        "description",
                                                        "分页游标文件 ID")),
                        "additionalProperties",
                        false);

        private static final Map<String, Object> SCHEMA_READ_SESSION_FILE = Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                        "file_id",
                                        Map.of("type", "string", "minLength", 1, "description", "会话文件 ID"),
                                        "offset",
                                        Map.of(
                                                        "type",
                                                        "integer",
                                                        "minimum",
                                                        0,
                                                        "description",
                                                        "文本读取起始字节偏移量"),
                                        "limit_bytes",
                                        Map.of(
                                                        "type",
                                                        "integer",
                                                        "minimum",
                                                        1,
                                                        "maximum",
                                                        SessionFileService.MAX_TEXT_READ_LIMIT,
                                                        "description",
                                                        "单次读取最大字节数")),
                        "required",
                        List.of("file_id"),
                        "additionalProperties",
                        false);

        private static final Map<String, Object> SCHEMA_KNOWLEDGE_SEARCH = Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                        "query",
                                        Map.of(
                                                        "type",
                                                        "string",
                                                        "minLength",
                                                        1,
                                                        "description",
                                                        "检索关键词或问题"),
                                        "limit",
                                        Map.of(
                                                        "type",
                                                        "integer",
                                                        "minimum",
                                                        1,
                                                        "maximum",
                                                        8,
                                                        "description",
                                                        "返回命中片段数量上限（1-8）")),
                        "required",
                        List.of("query"),
                        "additionalProperties",
                        false);

        private static Map<String, Object> buildSearchSessionHistorySchema(int defaultLimit, int maxLimit) {
                return Map.of(
                                "type", "object",
                                "properties", Map.of(
                                                "query", Map.of(
                                                                "type", "string",
                                                                "maxLength", 200,
                                                                "description", "可选检索关键词（留空时倒序列出当前会话最近的工具调用清单）"),
                                                "scope", Map.of(
                                                                "type", "string",
                                                                "enum", List.of("all", "tool_calls", "messages"),
                                                                "description", "检索范围：all（默认）、tool_calls 或 messages"),
                                                "limit", Map.of(
                                                                "type", "integer",
                                                                "minimum", 1,
                                                                "maximum", maxLimit,
                                                                "description",
                                                                "返回条数上限（1-" + maxLimit + "，默认 " + defaultLimit + "）")),
                                "additionalProperties", false);
        }

        private static Map<String, Object> buildGetToolCallResultSchema(int defaultLength, int maxLength) {
                return Map.of(
                                "type", "object",
                                "properties", Map.of(
                                                "tool_call_id", Map.of(
                                                                "type", "string",
                                                                "minLength", 1,
                                                                "description", "历史工具调用的 tool_call_id"),
                                                "part", Map.of(
                                                                "type", "string",
                                                                "enum", List.of("result", "arguments"),
                                                                "description",
                                                                "分片读取的目标字段：result（默认，读取返回结果）或 arguments（当入参超长被截断时，配合 offset/length 分片读取完整原始入参）"),
                                                "include_arguments", Map.of(
                                                                "type", "boolean",
                                                                "description", "part=result 时是否同时返回原始入参 JSON（默认 true）"),
                                                "offset", Map.of(
                                                                "type", "integer",
                                                                "minimum", 0,
                                                                "description", "目标字段的字符起始偏移量（默认 0）"),
                                                "length", Map.of(
                                                                "type", "integer",
                                                                "minimum", 1,
                                                                "maximum", maxLength,
                                                                "description",
                                                                "本次读取的最大字符数（1-" + maxLength + "，默认 " + defaultLength
                                                                                + "）")),
                                "required", List.of("tool_call_id"),
                                "additionalProperties", false);
        }

        private record BuiltinToolSpec(
                        String toolId,
                        String functionName,
                        String description,
                        Map<String, Object> schema,
                        boolean requiresApproval) {
        }

        private static final List<BuiltinToolSpec> CORE_SPECS = List.of(
                        new BuiltinToolSpec(
                                        BuiltinToolExecutor.MEMORY_SEARCH_TOOL_ID,
                                        "memory_search",
                                        "检索用户的个人全局记忆与当前项目记忆",
                                        SCHEMA_MEMORY_SEARCH,
                                        false),
                        new BuiltinToolSpec(
                                        BuiltinToolExecutor.MEMORY_SAVE_TOOL_ID,
                                        "memory_save",
                                        "保存用户的长期偏好、事实、决策或工作经历",
                                        SCHEMA_MEMORY_SAVE,
                                        false),
                        new BuiltinToolSpec(
                                        BuiltinToolExecutor.MEMORY_UPDATE_TOOL_ID,
                                        "memory_update",
                                        "按 memory_id 更新已有记忆的内容、分类或常驻状态",
                                        SCHEMA_MEMORY_UPDATE,
                                        false),
                        new BuiltinToolSpec(
                                        BuiltinToolExecutor.MEMORY_DELETE_TOOL_ID,
                                        "memory_delete",
                                        "按 memory_id 删除记忆（必须经用户明确要求并由用户审批确认）",
                                        SCHEMA_MEMORY_DELETE,
                                        true),
                        new BuiltinToolSpec(
                                        BuiltinToolExecutor.SESSION_FILE_LIST_TOOL_ID,
                                        "list_session_files",
                                        "列出当前会话上传的文件清单",
                                        SCHEMA_LIST_SESSION_FILES,
                                        false),
                        new BuiltinToolSpec(
                                        BuiltinToolExecutor.SESSION_FILE_READ_TOOL_ID,
                                        "read_session_file",
                                        "读取当前会话中指定文本文件的内容",
                                        SCHEMA_READ_SESSION_FILE,
                                        false),
                        new BuiltinToolSpec(
                                        BuiltinToolExecutor.KNOWLEDGE_SEARCH_TOOL_ID,
                                        "knowledge_search",
                                        "检索当前会话关联的企业知识库文档片段",
                                        SCHEMA_KNOWLEDGE_SEARCH,
                                        false),
                        new BuiltinToolSpec(
                                        BuiltinToolExecutor.SESSION_HISTORY_SEARCH_TOOL_ID,
                                        "search_session_history",
                                        "检索当前会话早期对话与工具调用记录（含子智能体调用）；留空 query 时列出最近工具调用清单",
                                        Map.of(),
                                        false),
                        new BuiltinToolSpec(
                                        BuiltinToolExecutor.TOOL_CALL_RESULT_GET_TOOL_ID,
                                        "get_tool_call_result",
                                        "按 tool_call_id 分片读取当前会话历史工具调用的原始入参与完整返回结果",
                                        Map.of(),
                                        false));

        private static final Map<String, BuiltinToolSpec> SPECS_BY_KEY;

        static {
                Map<String, BuiltinToolSpec> index = new LinkedHashMap<>();
                for (BuiltinToolSpec spec : CORE_SPECS) {
                        index.put(spec.toolId(), spec);
                        index.put(spec.functionName(), spec);
                }
                SPECS_BY_KEY = Map.copyOf(index);
        }

        private final BuiltinToolExecutor builtinToolExecutor;
        private final SessionMapper sessionMapper;
        private final ToolArgumentsValidator argumentsValidator;
        private final ToolRetryExecutor retryExecutor;
        private final ToolProperties toolProperties;

        public BuiltinCoreToolProvider(
                        BuiltinToolExecutor builtinToolExecutor,
                        SessionMapper sessionMapper,
                        ToolArgumentsValidator argumentsValidator,
                        ToolRetryExecutor retryExecutor) {
                this(
                                builtinToolExecutor,
                                sessionMapper,
                                argumentsValidator,
                                retryExecutor,
                                builtinToolExecutor != null
                                                ? builtinToolExecutor.getToolProperties()
                                                : new ToolProperties());
        }

        @Autowired
        public BuiltinCoreToolProvider(
                        BuiltinToolExecutor builtinToolExecutor,
                        SessionMapper sessionMapper,
                        ToolArgumentsValidator argumentsValidator,
                        ToolRetryExecutor retryExecutor,
                        ToolProperties toolProperties) {
                this.builtinToolExecutor = builtinToolExecutor;
                this.sessionMapper = sessionMapper;
                this.argumentsValidator = argumentsValidator;
                this.retryExecutor = retryExecutor;
                this.toolProperties = toolProperties != null ? toolProperties : new ToolProperties();
        }

        private Map<String, Object> resolveSchema(BuiltinToolSpec spec) {
                if (BuiltinToolExecutor.SESSION_HISTORY_SEARCH_TOOL_ID.equals(spec.toolId())) {
                        return buildSearchSessionHistorySchema(
                                        toolProperties.effectiveHistorySearchDefaultLimit(),
                                        toolProperties.effectiveHistorySearchMaxLimit());
                }
                if (BuiltinToolExecutor.TOOL_CALL_RESULT_GET_TOOL_ID.equals(spec.toolId())) {
                        return buildGetToolCallResultSchema(
                                        toolProperties.effectiveToolCallResultDefaultLength(),
                                        toolProperties.effectiveToolCallResultMaxLength());
                }
                return spec.schema();
        }

        @Override
        public int order() {
                return 10;
        }

        @Override
        public List<ToolDescriptor> listTools(ToolRunView run, ToolOptions options) {
                List<ToolDescriptor> descriptors = new ArrayList<>(CORE_SPECS.size());
                for (BuiltinToolSpec spec : CORE_SPECS) {
                        descriptors.add(
                                        new ToolDescriptor(
                                                        spec.toolId(),
                                                        spec.functionName(),
                                                        ToolProvider.buildFunctionTool(
                                                                        spec.functionName(), spec.description(),
                                                                        resolveSchema(spec))));
                }
                return descriptors;
        }

        @Override
        public boolean supports(String toolName) {
                return toolName != null && SPECS_BY_KEY.containsKey(toolName.trim());
        }

        @Override
        public PreparedToolCall prepare(
                        ToolRunView run,
                        ToolExecutionContext context,
                        boolean isSubagentRun,
                        Set<String> subagentAllowedToolIds) {
                String name = context.toolName().trim();
                BuiltinToolSpec spec = SPECS_BY_KEY.get(name);
                if (spec == null) {
                        return PreparedToolCall.failed(
                                        null, "builtin", false,
                                        ToolExecutionResult.error("tool_unavailable", "内置工具不可用。"));
                }
                if (isSubagentRun
                                && !ToolProvider.isToolAllowedForSubagent(subagentAllowedToolIds, spec.toolId(),
                                                name)) {
                        return PreparedToolCall.failed(
                                        spec.toolId(),
                                        "builtin",
                                        spec.requiresApproval(),
                                        ToolExecutionResult.error("subagent_tool_forbidden", "子智能体无权调用未授权工具: " + name));
                }
                ValidationResult validation = argumentsValidator.parseAndValidate(context.argumentsJson(),
                                resolveSchema(spec));
                if (!validation.valid()) {
                        return PreparedToolCall.failed(
                                        spec.toolId(),
                                        "builtin",
                                        spec.requiresApproval(),
                                        ToolExecutionResult.error("tool_arguments_invalid", validation.errorMessage()));
                }
                Map<String, Object> args = validation.arguments();
                boolean retryable = retryExecutor.getRetryPolicy().isRetryableReadOnlyBuiltin(spec.functionName());
                return PreparedToolCall.ready(
                                name,
                                spec.toolId(),
                                "builtin",
                                spec.requiresApproval(),
                                retryable,
                                ToolInterceptTarget.BUILTIN,
                                args,
                                null,
                                (execCtx, remainingTimeout) -> executeCore(run, name, retryable, execCtx, args));
        }

        private ToolExecutionResult executeCore(
                        ToolRunView run,
                        String name,
                        boolean allowRetry,
                        ToolExecutionContext execCtx,
                        Map<String, Object> args) {
                SessionEntity session = execCtx.sessionId() != null ? sessionMapper.selectById(execCtx.sessionId())
                                : null;
                // 保留 knowledgeBaseIds 的 null（未显式指定 -> 默认检索企业/部门库）与 []（显式跳过检索）语义
                BuiltinExecutionContext builtinCtx = new BuiltinExecutionContext(
                                execCtx.ownerId(),
                                execCtx.sessionId(),
                                session != null ? session.getProjectId() : null,
                                run != null ? run.knowledgeBaseIds() : null,
                                run != null ? run.evalTrialId() : null,
                                execCtx.options().retrieval());
                return retryExecutor.execute(
                                allowRetry,
                                false,
                                "tool_transient_error",
                                "只读检索工具临时不可用，请稍后重试。",
                                "tool_execution_failed",
                                "内置工具执行失败。",
                                timeout -> builtinToolExecutor.execute(name, builtinCtx, args));
        }
}
