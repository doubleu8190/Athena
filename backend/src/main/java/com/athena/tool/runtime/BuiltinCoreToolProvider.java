package com.athena.tool.runtime;

import com.athena.common.BuiltinToolIds;
import com.athena.common.JsonSchemaArgumentsValidator.ValidationOutcome;
import com.athena.config.JsonSchemas;
import com.athena.config.properties.ToolProperties;
import com.athena.file.service.SessionFileService;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.session.entity.SessionEntity;
import com.athena.session.service.SessionAccessService;
import com.athena.tool.pipeline.ToolSideEffectLevels;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptTarget;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 内置核心工具提供者（记忆管理、会话文件、企业知识库检索、会话历史回查）。 */
@Component
public class BuiltinCoreToolProvider implements ToolProvider {

    private static final Map<String, Object> SCHEMA_MEMORY_SAVE =
            JsonSchemas.parseObject(
                    """
                    {
                      "type": "object",
                      "properties": {
                        "content": {"type": "string", "minLength": 1, "maxLength": 500, "description": "要记住的简洁事实、偏好、决策或工作经历"},
                        "scope": {"type": "string", "enum": ["personal", "project"], "description": "作用域：personal 为跨会话个人记忆，project 为当前项目专属记忆"},
                        "category": {"type": "string", "enum": ["preference", "fact", "decision", "experience"], "description": "记忆分类"},
                        "pinned": {"type": "boolean", "description": "是否设为每轮自动注入的常驻记忆（仅限稳定核心偏好或关键约束）"}
                      },
                      "required": ["content"],
                      "additionalProperties": false
                    }\
                    """);

    private static final Map<String, Object> SCHEMA_MEMORY_SEARCH =
            JsonSchemas.parseObject(
                    """
                    {
                      "type": "object",
                      "properties": {
                        "query": {"type": "string", "minLength": 1, "maxLength": 300, "description": "检索问题或关键词"},
                        "scope": {"type": "string", "enum": ["all", "personal", "project"], "description": "检索作用域，默认 all"},
                        "category": {"type": "string", "enum": ["preference", "fact", "decision", "experience"], "description": "可选分类过滤"},
                        "limit": {"type": "integer", "minimum": 1, "maximum": 20, "description": "返回条数上限，默认 8"}
                      },
                      "required": ["query"],
                      "additionalProperties": false
                    }\
                    """);

    private static final Map<String, Object> SCHEMA_MEMORY_UPDATE =
            JsonSchemas.parseObject(
                    """
                    {
                      "type": "object",
                      "properties": {
                        "memory_id": {"type": "string", "minLength": 1, "maxLength": 64, "description": "要更新的记忆 ID（如 umem_xxx）"},
                        "content": {"type": "string", "minLength": 1, "maxLength": 500, "description": "更新后的记忆正文"},
                        "category": {"type": "string", "enum": ["preference", "fact", "decision", "experience"], "description": "更新后的分类"},
                        "pinned": {"type": "boolean", "description": "是否常驻"}
                      },
                      "required": ["memory_id"],
                      "additionalProperties": false
                    }\
                    """);

    private static final Map<String, Object> SCHEMA_MEMORY_DELETE =
            JsonSchemas.parseObject(
                    """
                    {
                      "type": "object",
                      "properties": {
                        "memory_id": {"type": "string", "minLength": 1, "maxLength": 64, "description": "要删除的记忆 ID（如 umem_xxx）"},
                        "reason": {"type": "string", "minLength": 1, "maxLength": 200, "description": "向用户展示的删除原因说明"}
                      },
                      "required": ["memory_id", "reason"],
                      "additionalProperties": false
                    }\
                    """);

    private static final Map<String, Object> SCHEMA_LIST_SESSION_FILES =
            JsonSchemas.parseObject(
                    """
                    {
                      "type": "object",
                      "properties": {
                        "limit": {"type": "integer", "minimum": 1, "maximum": 100, "description": "每页返回文件数量上限（1-100）"},
                        "after_file_id": {"type": "string", "minLength": 1, "description": "分页游标文件 ID"}
                      },
                      "additionalProperties": false
                    }\
                    """);

    private static final Map<String, Object> SCHEMA_READ_SESSION_FILE =
            JsonSchemas.parseObject(
                    """
                    {
                      "type": "object",
                      "properties": {
                        "file_id": {"type": "string", "minLength": 1, "description": "会话文件 ID"},
                        "offset": {"type": "integer", "minimum": 0, "description": "文本读取起始字节偏移量"},
                        "limit_bytes": {"type": "integer", "minimum": 1, "maximum": %d, "description": "单次读取最大字节数"}
                      },
                      "required": ["file_id"],
                      "additionalProperties": false
                    }\
                    """
                            .formatted(SessionFileService.MAX_TEXT_READ_LIMIT));

    private static final Map<String, Object> SCHEMA_KNOWLEDGE_SEARCH =
            JsonSchemas.parseObject(
                    """
                    {
                      "type": "object",
                      "properties": {
                        "query": {"type": "string", "minLength": 1, "description": "检索关键词或问题"},
                        "limit": {"type": "integer", "minimum": 1, "maximum": 8, "description": "返回命中片段数量上限（1-8）"}
                      },
                      "required": ["query"],
                      "additionalProperties": false
                    }\
                    """);

    private static final Map<String, Object> SCHEMA_REQUEST_USER_INPUT =
            JsonSchemas.parseObject(
                    """
                    {
                      "type": "object",
                      "properties": {
                        "question": {"type": "string", "minLength": 1, "maxLength": 2000, "description": "向用户提出的简明、聚焦的澄清问题，支持 Markdown"},
                        "options": {
                          "type": "array",
                          "maxItems": 12,
                          "items": {"type": "string", "minLength": 1, "maxLength": 200},
                          "description": "可选的快捷候选选项列表"
                        },
                        "allow_multiple": {"type": "boolean", "description": "当提供 options 时是否允许多选，默认 false"}
                      },
                      "required": ["question"],
                      "additionalProperties": false
                    }\
                    """);

    private static Map<String, Object> buildSearchSessionHistorySchema(
            int defaultLimit, int maxLimit) {
        return JsonSchemas.parseObject(
                """
                {
                  "type": "object",
                  "properties": {
                    "query": {"type": "string", "maxLength": 200, "description": "可选检索关键词（留空时倒序列出当前会话最近的工具调用清单）"},
                    "scope": {"type": "string", "enum": ["all", "tool_calls", "messages"], "description": "检索范围：all（默认）、tool_calls 或 messages"},
                    "limit": {"type": "integer", "minimum": 1, "maximum": %d, "description": "返回条数上限（1-%d，默认 %d）"},
                    "start_seq": {"type": "integer", "minimum": 1, "description": "可选起始消息序号（与 end_seq 配合按 seq 区间展开原始对话消息）"},
                    "end_seq": {"type": "integer", "minimum": 1, "description": "可选结束消息序号（与 start_seq 配合按 seq 区间展开原始对话消息）"}
                  },
                  "additionalProperties": false
                }\
                """
                        .formatted(maxLimit, maxLimit, defaultLimit));
    }

    private static Map<String, Object> buildGetToolCallResultSchema(
            int defaultLength, int maxLength) {
        return JsonSchemas.parseObject(
                """
                {
                  "type": "object",
                  "properties": {
                    "tool_call_id": {"type": "string", "minLength": 1, "description": "历史工具调用的 tool_call_id"},
                    "part": {"type": "string", "enum": ["result", "arguments"], "description": "分片读取的目标字段：result（默认，读取返回结果）或 arguments（当入参超长被截断时，配合 offset/length 分片读取完整原始入参）"},
                    "include_arguments": {"type": "boolean", "description": "part=result 时是否同时返回原始入参 JSON（offset=0 时默认 true，分页续读 offset>0 时默认 false）"},
                    "offset": {"type": "integer", "minimum": 0, "description": "目标字段的字符起始偏移量（默认 0）"},
                    "length": {"type": "integer", "minimum": 1, "maximum": %d, "description": "本次读取的最大字符数（1-%d，默认 %d）"},
                    "query": {"type": "string", "maxLength": 200, "description": "可选关键词检索（按空格分词大小写不敏感匹配，返回最多 20 个命中片段及前后 2 行上下文）"}
                  },
                  "required": ["tool_call_id"],
                  "additionalProperties": false
                }\
                """
                        .formatted(maxLength, maxLength, defaultLength));
    }

    private record BuiltinToolSpec(
            String toolId,
            String functionName,
            String description,
            Map<String, Object> schema,
            boolean requiresApproval,
            String sideEffectLevel) {}

    private static final List<BuiltinToolSpec> CORE_SPECS =
            List.of(
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.MEMORY_SEARCH_TOOL_ID,
                            "memory_search",
                            "检索用户的个人全局记忆与当前项目记忆",
                            SCHEMA_MEMORY_SEARCH,
                            false,
                            ToolSideEffectLevels.READ),
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.MEMORY_SAVE_TOOL_ID,
                            "memory_save",
                            "保存用户的长期偏好、事实、决策或工作经历",
                            SCHEMA_MEMORY_SAVE,
                            false,
                            ToolSideEffectLevels.WRITE),
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.MEMORY_UPDATE_TOOL_ID,
                            "memory_update",
                            "按 memory_id 更新已有记忆的内容、分类或常驻状态",
                            SCHEMA_MEMORY_UPDATE,
                            false,
                            ToolSideEffectLevels.WRITE),
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.MEMORY_DELETE_TOOL_ID,
                            "memory_delete",
                            "按 memory_id 删除记忆（必须经用户明确要求并由用户审批确认）",
                            SCHEMA_MEMORY_DELETE,
                            true,
                            ToolSideEffectLevels.WRITE),
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.SESSION_FILE_LIST_TOOL_ID,
                            "list_session_files",
                            "列出当前会话上传的文件清单",
                            SCHEMA_LIST_SESSION_FILES,
                            false,
                            ToolSideEffectLevels.READ),
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.SESSION_FILE_READ_TOOL_ID,
                            "read_session_file",
                            "读取当前会话中指定文本文件的内容",
                            SCHEMA_READ_SESSION_FILE,
                            false,
                            ToolSideEffectLevels.READ),
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.KNOWLEDGE_SEARCH_TOOL_ID,
                            "knowledge_search",
                            "检索当前会话关联的企业知识库文档片段",
                            SCHEMA_KNOWLEDGE_SEARCH,
                            false,
                            ToolSideEffectLevels.READ),
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.SESSION_HISTORY_SEARCH_TOOL_ID,
                            "search_session_history",
                            "检索当前会话早期对话与工具调用记录（含子智能体调用）；留空 query 时列出最近工具调用清单",
                            Map.of(),
                            false,
                            ToolSideEffectLevels.READ),
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.TOOL_CALL_RESULT_GET_TOOL_ID,
                            "get_tool_call_result",
                            "按 tool_call_id 读取历史工具调用原值；查找特定字段或记录时优先传 query 按关键词精准匹配，仅在需要顺序浏览时再按"
                                    + " offset/length 分片读取",
                            Map.of(),
                            false,
                            ToolSideEffectLevels.READ),
                    new BuiltinToolSpec(
                            BuiltinToolIds.REQUEST_USER_INPUT_TOOL_ID,
                            BuiltinToolIds.REQUEST_USER_INPUT_FUNCTION_NAME,
                            "当缺少继续完成任务所必需的关键前置条件且无法从已有上下文或工具获取时，向用户提出一个聚焦的澄清问题；有明确枚举候选时通过 options"
                                    + " 提供快捷选项",
                            SCHEMA_REQUEST_USER_INPUT,
                            false,
                            ToolSideEffectLevels.READ));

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
    private final SessionAccessService sessionAccessService;
    private final ToolArgumentsValidator argumentsValidator;
    private final ToolRetryExecutor retryExecutor;
    private final ToolProperties toolProperties;

    @Autowired
    public BuiltinCoreToolProvider(
            BuiltinToolExecutor builtinToolExecutor,
            SessionAccessService sessionAccessService,
            ToolArgumentsValidator argumentsValidator,
            ToolRetryExecutor retryExecutor,
            ToolProperties toolProperties) {
        this.builtinToolExecutor = builtinToolExecutor;
        this.sessionAccessService = sessionAccessService;
        this.argumentsValidator = argumentsValidator;
        this.retryExecutor = retryExecutor;
        this.toolProperties = toolProperties != null ? toolProperties : ToolProperties.defaults();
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
                            new LlmToolDefinition(
                                    spec.functionName(), spec.description(), resolveSchema(spec)),
                            spec.requiresApproval(),
                            false,
                            spec.sideEffectLevel()));
        }
        return descriptors;
    }

    @Override
    public boolean supports(String toolName) {
        return toolName != null && SPECS_BY_KEY.containsKey(toolName.trim());
    }

    @Override
    public PreparedToolCall prepare(ToolRunView run, ToolExecutionContext context) {
        String name = context.toolName().trim();
        BuiltinToolSpec spec = SPECS_BY_KEY.get(name);
        if (spec == null) {
            return PreparedToolCall.failed(
                    null,
                    "builtin",
                    false,
                    ToolExecutionResult.error("tool_unavailable", "内置工具不可用。"));
        }
        ValidationOutcome validation =
                argumentsValidator.parseAndValidate(context.argumentsJson(), resolveSchema(spec));
        if (!validation.valid()) {
            return PreparedToolCall.failed(
                    spec.toolId(),
                    "builtin",
                    spec.requiresApproval(),
                    ToolExecutionResult.error("tool_arguments_invalid", validation.errorMessage()));
        }
        Map<String, Object> args = validation.arguments();
        if (BuiltinToolIds.REQUEST_USER_INPUT_TOOL_ID.equals(spec.toolId())) {
            String question = args.get("question") instanceof String s ? s.trim() : "";
            if (question.isEmpty()) {
                return PreparedToolCall.failed(
                        spec.toolId(),
                        "builtin",
                        false,
                        ToolExecutionResult.error("tool_arguments_invalid", "question 不能为空。"));
            }
            List<String> normalizedOptions = normalizeUserInputOptions(args.get("options"));
            boolean allowMultiple =
                    !normalizedOptions.isEmpty() && Boolean.TRUE.equals(args.get("allow_multiple"));
            Map<String, Object> normalizedArgs = new LinkedHashMap<>();
            normalizedArgs.put("question", question);
            normalizedArgs.put("options", normalizedOptions);
            normalizedArgs.put("allow_multiple", allowMultiple);
            return PreparedToolCall.ready(
                    name,
                    spec.toolId(),
                    "builtin",
                    false,
                    false,
                    ToolInterceptTarget.BUILTIN,
                    Map.copyOf(normalizedArgs),
                    null,
                    (execCtx, remainingTimeout) ->
                            ToolExecutionResult.error(
                                    "user_input_suspend_required",
                                    "request_user_input 须由工具轮次协调器挂起处理。"));
        }
        boolean retryable =
                retryExecutor.getRetryPolicy().isRetryableReadOnlyBuiltin(spec.functionName());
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
        SessionEntity session =
                execCtx.sessionId() != null
                        ? sessionAccessService.findById(execCtx.sessionId())
                        : null;
        // 保留 knowledgeBaseIds 的 null（未显式指定 -> 默认检索企业/部门库）与 []（显式跳过检索）语义
        BuiltinExecutionContext builtinCtx =
                new BuiltinExecutionContext(
                        execCtx.ownerId(),
                        execCtx.sessionId(),
                        session != null ? session.getProjectId() : null,
                        run != null ? run.knowledgeBaseIds() : null,
                        run != null ? run.evalTrialId() : null,
                        execCtx.options().retrieval());
        ToolRetryExecutor.RetryOptions retryOptions =
                new ToolRetryExecutor.RetryOptions(
                        allowRetry,
                        false,
                        "tool_transient_error",
                        "只读检索工具临时不可用，请稍后重试。",
                        "tool_execution_failed",
                        "内置工具执行失败。");
        return retryExecutor.execute(
                retryOptions, timeout -> builtinToolExecutor.execute(name, builtinCtx, args));
    }

    private static List<String> normalizeUserInputOptions(Object rawOptions) {
        if (!(rawOptions instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<String> normalized = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof String s) {
                String trimmed = s.trim();
                if (!trimmed.isEmpty() && !normalized.contains(trimmed)) {
                    normalized.add(trimmed);
                }
            }
        }
        return List.copyOf(normalized);
    }
}
