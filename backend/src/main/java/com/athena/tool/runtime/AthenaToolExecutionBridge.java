package com.athena.tool.runtime;

import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.model.ResourceType;
import com.athena.config.AthenaProperties;
import com.athena.config.JacksonConfig;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.file.service.SessionFileService;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.service.McpService;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.mcp.client.McpTransportClient;
import com.athena.run.entity.RunEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.service.RunSnapshotService;
import com.athena.run.worker.RunExecutionOptions.ToolOptions;
import com.athena.run.worker.ToolExecutionBridge;
import com.athena.sandbox.SandboxModels;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.athena.sandbox.SandboxToolExecutor;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.model.SkillModels;
import com.athena.skill.runtime.SkillScriptExecutor;
import com.athena.skill.runtime.SkillScriptExecutor.ScriptExecutionOutcome;
import com.athena.skill.service.SkillService;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.model.SubagentModels;
import com.athena.subagent.service.SubagentService;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinToolOutcome;
import com.athena.tool.runtime.ToolArgumentsValidator.ValidationResult;
import com.athena.tool.model.ToolModels;
import com.athena.tool.model.ToolModels.FormattedToolArgument;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import com.athena.tool.service.ToolApprovalFormatter;

/**
 * Athena 统一工具执行桥接器（@Primary）：聚合内置工具、MCP 工具、Skills 与 Subagents，并实时执行权限过滤与分发。
 */
@Component
@Primary
public class AthenaToolExecutionBridge implements ToolExecutionBridge {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final Duration DEFAULT_MCP_TIMEOUT = Duration.ofSeconds(30);

    private static final Map<String, Object> SCHEMA_MEMORY_SAVE =
            Map.of(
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

    private static final Map<String, Object> SCHEMA_MEMORY_SEARCH =
            Map.of(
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

    private static final Map<String, Object> SCHEMA_MEMORY_UPDATE =
            Map.of(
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

    private static final Map<String, Object> SCHEMA_MEMORY_DELETE =
            Map.of(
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

    private static final Map<String, Object> SCHEMA_LIST_SESSION_FILES =
            Map.of(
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

    private static final Map<String, Object> SCHEMA_READ_SESSION_FILE =
            Map.of(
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

    private static final Map<String, Object> SCHEMA_KNOWLEDGE_SEARCH =
            Map.of(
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

    private static final Map<String, Object> SCHEMA_SKILL_LOAD =
            Map.of(
                    "type",
                    "object",
                    "properties",
                    Map.of(
                            "slug",
                            Map.of("type", "string", "minLength", 1, "description", "技能 slug")),
                    "required",
                    List.of("slug"),
                    "additionalProperties",
                    false);

    private static final Map<String, Object> SCHEMA_SKILL_READ_RESOURCE =
            Map.of(
                    "type",
                    "object",
                    "properties",
                    Map.of(
                            "slug",
                            Map.of("type", "string", "minLength", 1),
                            "path",
                            Map.of("type", "string", "minLength", 1)),
                    "required",
                    List.of("slug", "path"),
                    "additionalProperties",
                    false);

    private static final Map<String, Object> SCHEMA_SKILL_EXECUTE =
            Map.of(
                    "type",
                    "object",
                    "properties",
                    Map.of(
                            "slug",
                            Map.of("type", "string", "minLength", 1),
                            "script_path",
                            Map.of("type", "string", "minLength", 1),
                            "parameters",
                            Map.of("type", "object")),
                    "required",
                    List.of("slug", "script_path"),
                    "additionalProperties",
                    false);

    private static final Map<String, Object> SCHEMA_SANDBOX_EXECUTE =
            Map.of(
                    "type",
                    "object",
                    "properties",
                    Map.of(
                            "runtime",
                            Map.of(
                                    "type",
                                    "string",
                                    "enum",
                                    List.of("python", "bash", "sh", "node", "auto"),
                                    "description",
                                    "脚本运行环境：python（预装 numpy/pandas/scipy/matplotlib/seaborn/openpyxl/pypdf/python-docx/pillow 等）、bash、sh、node 或 auto"),
                            "script",
                            Map.of(
                                    "type",
                                    "string",
                                    "minLength",
                                    1,
                                    "maxLength",
                                    SandboxModels.MAX_INLINE_SCRIPT_CHARS,
                                    "description",
                                    "要执行的完整脚本代码。输入文件位于 /workspace/inputs/，生成供用户下载的文件请写入 /workspace/outputs/"),
                            "purpose",
                            Map.of(
                                    "type",
                                    "string",
                                    "maxLength",
                                    200,
                                    "description",
                                    "简述本次脚本执行目的，用于人工审批卡片展示"),
                            "input_file_ids",
                            Map.of(
                                    "type",
                                    "array",
                                    "items",
                                    Map.of("type", "string", "minLength", 1),
                                    "maxItems",
                                    20,
                                    "description",
                                    "需要挂载到 /workspace/inputs/ 的会话文件 ID 列表"),
                            "timeout_seconds",
                            Map.of(
                                    "type",
                                    "integer",
                                    "minimum",
                                    1,
                                    "maximum",
                                    180,
                                    "description",
                                    "执行超时秒数（可选，默认 60 秒）")),
                    "required",
                    List.of("runtime", "script"),
                    "additionalProperties",
                    false);

    private static final Map<String, Object> SCHEMA_SEARCH_SESSION_HISTORY =
            Map.of(
                    "type",
                    "object",
                    "properties",
                    Map.of(
                            "query",
                            Map.of(
                                    "type",
                                    "string",
                                    "maxLength",
                                    200,
                                    "description",
                                    "可选检索关键词（留空时倒序列出当前会话最近的工具调用清单）"),
                            "scope",
                            Map.of(
                                    "type",
                                    "string",
                                    "enum",
                                    List.of("all", "tool_calls", "messages"),
                                    "description",
                                    "检索范围：all（默认）、tool_calls 或 messages"),
                            "limit",
                            Map.of(
                                    "type",
                                    "integer",
                                    "minimum",
                                    1,
                                    "maximum",
                                    20,
                                    "description",
                                    "返回条数上限（1-20，默认 10）")),
                    "additionalProperties",
                    false);

    private static final Map<String, Object> SCHEMA_GET_TOOL_CALL_RESULT =
            Map.of(
                    "type",
                    "object",
                    "properties",
                    Map.of(
                            "tool_call_id",
                            Map.of(
                                    "type",
                                    "string",
                                    "minLength",
                                    1,
                                    "description",
                                    "历史工具调用的 tool_call_id"),
                            "part",
                            Map.of(
                                    "type",
                                    "string",
                                    "enum",
                                    List.of("result", "arguments"),
                                    "description",
                                    "分片读取的目标字段：result（默认，读取返回结果）或 arguments（当入参超长被截断时，配合 offset/length 分片读取完整原始入参）"),
                            "include_arguments",
                            Map.of(
                                    "type",
                                    "boolean",
                                    "description",
                                    "part=result 时是否同时返回原始入参 JSON（默认 true）"),
                            "offset",
                            Map.of(
                                    "type",
                                    "integer",
                                    "minimum",
                                    0,
                                    "description",
                                    "目标字段的字符起始偏移量（默认 0）"),
                            "length",
                            Map.of(
                                    "type",
                                    "integer",
                                    "minimum",
                                    1,
                                    "maximum",
                                    16000,
                                    "description",
                                    "本次读取的最大字符数（1-16000，默认 4000）")),
                    "required",
                    List.of("tool_call_id"),
                    "additionalProperties",
                    false);

    private static final Map<String, Object> SCHEMA_DISPATCH_SUBAGENTS =
            Map.of(
                    "type",
                    "object",
                    "properties",
                    Map.of(
                            "subagent_slug",
                            Map.of("type", "string", "minLength", 1),
                            "task",
                            Map.of("type", "string", "minLength", 1)),
                    "required",
                    List.of("subagent_slug", "task"),
                    "additionalProperties",
                    false);

    private record BuiltinToolSpec(
            String toolId,
            String functionName,
            String description,
            Map<String, Object> schema,
            boolean core,
            boolean alwaysApprovalFree) {}

    private static final List<BuiltinToolSpec> BUILTIN_TOOLS =
            List.of(
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.MEMORY_SEARCH_TOOL_ID,
                            "memory_search",
                            "检索用户的个人全局记忆与当前项目记忆",
                            SCHEMA_MEMORY_SEARCH,
                            true,
                            true),
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.MEMORY_SAVE_TOOL_ID,
                            "memory_save",
                            "保存用户的长期偏好、事实、决策或工作经历",
                            SCHEMA_MEMORY_SAVE,
                            true,
                            true),
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.MEMORY_UPDATE_TOOL_ID,
                            "memory_update",
                            "按 memory_id 更新已有记忆的内容、分类或常驻状态",
                            SCHEMA_MEMORY_UPDATE,
                            true,
                            true),
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.MEMORY_DELETE_TOOL_ID,
                            "memory_delete",
                            "按 memory_id 删除记忆（必须经用户明确要求并由用户审批确认）",
                            SCHEMA_MEMORY_DELETE,
                            true,
                            false),
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.SESSION_FILE_LIST_TOOL_ID,
                            "list_session_files",
                            "列出当前会话上传的文件清单",
                            SCHEMA_LIST_SESSION_FILES,
                            true,
                            true),
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.SESSION_FILE_READ_TOOL_ID,
                            "read_session_file",
                            "读取当前会话中指定文本文件的内容",
                            SCHEMA_READ_SESSION_FILE,
                            true,
                            true),
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.KNOWLEDGE_SEARCH_TOOL_ID,
                            "knowledge_search",
                            "检索当前会话关联的企业知识库文档片段",
                            SCHEMA_KNOWLEDGE_SEARCH,
                            true,
                            true),
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.SESSION_HISTORY_SEARCH_TOOL_ID,
                            "search_session_history",
                            "检索当前会话早期对话与工具调用记录（含子智能体调用）；留空 query 时列出最近工具调用清单",
                            SCHEMA_SEARCH_SESSION_HISTORY,
                            true,
                            true),
                    new BuiltinToolSpec(
                            BuiltinToolExecutor.TOOL_CALL_RESULT_GET_TOOL_ID,
                            "get_tool_call_result",
                            "按 tool_call_id 分片读取当前会话历史工具调用的原始入参与完整返回结果",
                            SCHEMA_GET_TOOL_CALL_RESULT,
                            true,
                            true),
                    new BuiltinToolSpec(
                            SkillModels.SKILL_LOAD_TOOL_ID,
                            "skill_load",
                            null,
                            SCHEMA_SKILL_LOAD,
                            false,
                            true),
                    new BuiltinToolSpec(
                            SkillModels.SKILL_READ_RESOURCE_TOOL_ID,
                            "skill_read_resource",
                            "读取技能包内的模板或参考文件",
                            SCHEMA_SKILL_READ_RESOURCE,
                            false,
                            true),
                    new BuiltinToolSpec(
                            SkillModels.SKILL_EXECUTE_TOOL_ID,
                            "skill_execute",
                            "执行已启用技能包中声明的脚本（支持 Python / Bash / Node.js）",
                            SCHEMA_SKILL_EXECUTE,
                            false,
                            false),
                    new BuiltinToolSpec(
                            SandboxModels.SANDBOX_EXECUTE_TOOL_ID,
                            SandboxModels.SANDBOX_EXECUTE_FUNCTION_NAME,
                            null,
                            SCHEMA_SANDBOX_EXECUTE,
                            false,
                            false),
                    new BuiltinToolSpec(
                            SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID,
                            "dispatch_subagents",
                            null,
                            SCHEMA_DISPATCH_SUBAGENTS,
                            false,
                            true));

    private static final Map<String, BuiltinToolSpec> BUILTIN_TOOLS_BY_KEY;

    static {
        Map<String, BuiltinToolSpec> index = new LinkedHashMap<>();
        for (BuiltinToolSpec spec : BUILTIN_TOOLS) {
            index.put(spec.toolId(), spec);
            index.put(spec.functionName(), spec);
            if (BuiltinToolExecutor.MEMORY_SAVE_TOOL_ID.equals(spec.toolId())) {
                index.put(BuiltinToolExecutor.SAVE_USER_MEMORY_TOOL_ID, spec);
                index.put("save_user_memory", spec);
            }
        }
        BUILTIN_TOOLS_BY_KEY = Map.copyOf(index);
    }

    private final BuiltinToolExecutor builtinToolExecutor;
    private final McpServerMapper mcpServerMapper;
    private final McpToolMapper mcpToolMapper;
    private final McpService mcpService;
    private final McpTransportClient mcpTransportClient;
    private final SkillService skillService;
    private final SkillScriptExecutor skillScriptExecutor;
    private final SubagentService subagentService;
    private final AccessPolicyService accessPolicyService;
    private final ToolApprovalFormatter approvalFormatter;
    private final RunMapper runMapper;
    private final SessionMapper sessionMapper;
    private final SessionFileMapper sessionFileMapper;
    private final ToolArgumentsValidator argumentsValidator;
    private final SandboxToolExecutor sandboxToolExecutor;
    private final AthenaProperties athenaProperties;
    private final McpIdentityArgumentBinder identityArgumentBinder;
    private final RunSnapshotService runSnapshotService;
    private volatile ToolRetryPolicy retryPolicy;
    private volatile Sleeper sleeper = Thread::sleep;

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    public AthenaToolExecutionBridge(
            BuiltinToolExecutor builtinToolExecutor,
            McpServerMapper mcpServerMapper,
            McpToolMapper mcpToolMapper,
            McpService mcpService,
            McpTransportClient mcpTransportClient,
            SkillService skillService,
            SkillScriptExecutor skillScriptExecutor,
            SubagentService subagentService,
            AccessPolicyService accessPolicyService,
            ToolApprovalFormatter approvalFormatter,
            RunMapper runMapper,
            Optional<SessionMapper> sessionMapper,
            ToolArgumentsValidator argumentsValidator) {
        this(
                builtinToolExecutor,
                mcpServerMapper,
                mcpToolMapper,
                mcpService,
                mcpTransportClient,
                skillService,
                skillScriptExecutor,
                subagentService,
                accessPolicyService,
                approvalFormatter,
                runMapper,
                sessionMapper,
                Optional.empty(),
                argumentsValidator,
                Optional.empty(),
                Optional.empty(),
                Optional.empty());
    }

    public AthenaToolExecutionBridge(
            BuiltinToolExecutor builtinToolExecutor,
            McpServerMapper mcpServerMapper,
            McpToolMapper mcpToolMapper,
            McpService mcpService,
            McpTransportClient mcpTransportClient,
            SkillService skillService,
            SkillScriptExecutor skillScriptExecutor,
            SubagentService subagentService,
            AccessPolicyService accessPolicyService,
            ToolApprovalFormatter approvalFormatter,
            RunMapper runMapper,
            Optional<SessionMapper> sessionMapper,
            Optional<SessionFileMapper> sessionFileMapper,
            ToolArgumentsValidator argumentsValidator) {
        this(
                builtinToolExecutor,
                mcpServerMapper,
                mcpToolMapper,
                mcpService,
                mcpTransportClient,
                skillService,
                skillScriptExecutor,
                subagentService,
                accessPolicyService,
                approvalFormatter,
                runMapper,
                sessionMapper,
                sessionFileMapper,
                argumentsValidator,
                Optional.empty(),
                Optional.empty(),
                Optional.empty());
    }

    public AthenaToolExecutionBridge(
            BuiltinToolExecutor builtinToolExecutor,
            McpServerMapper mcpServerMapper,
            McpToolMapper mcpToolMapper,
            McpService mcpService,
            McpTransportClient mcpTransportClient,
            SkillService skillService,
            SkillScriptExecutor skillScriptExecutor,
            SubagentService subagentService,
            AccessPolicyService accessPolicyService,
            ToolApprovalFormatter approvalFormatter,
            RunMapper runMapper,
            Optional<SessionMapper> sessionMapper,
            Optional<SessionFileMapper> sessionFileMapper,
            ToolArgumentsValidator argumentsValidator,
            Optional<SandboxToolExecutor> sandboxToolExecutor,
            Optional<AthenaProperties> athenaProperties) {
        this(
                builtinToolExecutor,
                mcpServerMapper,
                mcpToolMapper,
                mcpService,
                mcpTransportClient,
                skillService,
                skillScriptExecutor,
                subagentService,
                accessPolicyService,
                approvalFormatter,
                runMapper,
                sessionMapper,
                sessionFileMapper,
                argumentsValidator,
                sandboxToolExecutor,
                athenaProperties,
                Optional.empty(),
                Optional.empty());
    }

    public AthenaToolExecutionBridge(
            BuiltinToolExecutor builtinToolExecutor,
            McpServerMapper mcpServerMapper,
            McpToolMapper mcpToolMapper,
            McpService mcpService,
            McpTransportClient mcpTransportClient,
            SkillService skillService,
            SkillScriptExecutor skillScriptExecutor,
            SubagentService subagentService,
            AccessPolicyService accessPolicyService,
            ToolApprovalFormatter approvalFormatter,
            RunMapper runMapper,
            Optional<SessionMapper> sessionMapper,
            Optional<SessionFileMapper> sessionFileMapper,
            ToolArgumentsValidator argumentsValidator,
            Optional<SandboxToolExecutor> sandboxToolExecutor,
            Optional<AthenaProperties> athenaProperties,
            Optional<McpIdentityArgumentBinder> identityArgumentBinder) {
        this(
                builtinToolExecutor,
                mcpServerMapper,
                mcpToolMapper,
                mcpService,
                mcpTransportClient,
                skillService,
                skillScriptExecutor,
                subagentService,
                accessPolicyService,
                approvalFormatter,
                runMapper,
                sessionMapper,
                sessionFileMapper,
                argumentsValidator,
                sandboxToolExecutor,
                athenaProperties,
                identityArgumentBinder,
                Optional.empty());
    }

    @Autowired
    public AthenaToolExecutionBridge(
            BuiltinToolExecutor builtinToolExecutor,
            McpServerMapper mcpServerMapper,
            McpToolMapper mcpToolMapper,
            McpService mcpService,
            McpTransportClient mcpTransportClient,
            SkillService skillService,
            SkillScriptExecutor skillScriptExecutor,
            SubagentService subagentService,
            AccessPolicyService accessPolicyService,
            ToolApprovalFormatter approvalFormatter,
            RunMapper runMapper,
            Optional<SessionMapper> sessionMapper,
            Optional<SessionFileMapper> sessionFileMapper,
            ToolArgumentsValidator argumentsValidator,
            Optional<SandboxToolExecutor> sandboxToolExecutor,
            Optional<AthenaProperties> athenaProperties,
            Optional<McpIdentityArgumentBinder> identityArgumentBinder,
            Optional<RunSnapshotService> runSnapshotService) {
        this.builtinToolExecutor = builtinToolExecutor;
        this.mcpServerMapper = mcpServerMapper;
        this.mcpToolMapper = mcpToolMapper;
        this.mcpService = mcpService;
        this.mcpTransportClient = mcpTransportClient;
        this.skillService = skillService;
        this.skillScriptExecutor = skillScriptExecutor;
        this.subagentService = subagentService;
        this.accessPolicyService = accessPolicyService;
        this.approvalFormatter = approvalFormatter;
        this.runMapper = runMapper;
        this.sessionMapper = sessionMapper != null ? sessionMapper.orElse(null) : null;
        this.sessionFileMapper = sessionFileMapper != null ? sessionFileMapper.orElse(null) : null;
        this.argumentsValidator =
                argumentsValidator != null ? argumentsValidator : new ToolArgumentsValidator();
        this.sandboxToolExecutor =
                sandboxToolExecutor != null ? sandboxToolExecutor.orElse(null) : null;
        this.athenaProperties = athenaProperties != null ? athenaProperties.orElse(null) : null;
        this.identityArgumentBinder =
                identityArgumentBinder != null ? identityArgumentBinder.orElse(null) : null;
        this.runSnapshotService =
                runSnapshotService != null ? runSnapshotService.orElse(null) : null;
        this.retryPolicy = ToolRetryPolicy.from(this.athenaProperties);
    }

    void setRetryPolicyForTest(ToolRetryPolicy retryPolicy) {
        this.retryPolicy = retryPolicy != null ? retryPolicy : ToolRetryPolicy.defaults();
    }

    void setSleeperForTest(Sleeper sleeper) {
        this.sleeper = sleeper != null ? sleeper : Thread::sleep;
    }

    /**
     * 为当前 Run 实时聚合并过滤可用工具定义列表（内置 + 权限内 MCP + 权限内 Skills + 权限内 Subagents）。
     */
    @Override
    public List<Map<String, Object>> listToolsForRun(RunEntity run) {
        return listToolsForRun(run, ToolOptions.DEFAULT);
    }

    @Override
    public List<Map<String, Object>> listToolsForRun(RunEntity run, ToolOptions options) {
        if (run == null || run.getOwnerId() == null || run.getOwnerId().isBlank()) {
            return List.of();
        }
        String userId = run.getOwnerId();
        List<Map<String, Object>> tools = new ArrayList<>();

        // 1. 内置核心工具
        for (BuiltinToolSpec spec : BUILTIN_TOOLS) {
            if (spec.core()) {
                tools.add(buildFunctionTool(spec.functionName(), spec.description(), spec.schema()));
            }
        }

        // 1.5 受控隔离沙盒执行工具（按配置开关暴露，默认需审批）
        if (isSandboxToolEnabled()) {
            tools.add(
                    buildFunctionTool(
                            SandboxModels.SANDBOX_EXECUTE_FUNCTION_NAME,
                            "在隔离沙盒容器中执行临时编写的 Python / Bash / Node.js 脚本（完全断网，预装 pandas/openpyxl/matplotlib/pypdf 等常用库；会话输入文件位于 /workspace/inputs/，写入 /workspace/outputs/ 的产物会自动保存为可下载的会话文件）",
                            SCHEMA_SANDBOX_EXECUTE));
        }

        // 2. 实时权限过滤后的启用 MCP 工具
        Map<String, String> mcpModelToId = new LinkedHashMap<>();
        for (McpToolEntity mcpTool : listReadableEnabledMcpTools(userId)) {
            if (!options.allowsMcpServer(mcpTool.getServerId())) {
                continue;
            }
            mcpModelToId.put(mcpTool.getFunctionName(), mcpTool.getId());
            Map<String, Object> rawSchema =
                    mcpTool.getInputSchemaJson() != null
                            ? mcpTool.getInputSchemaJson()
                            : Map.of("type", "object", "properties", Map.of());
            Map<String, Object> schema =
                    identityArgumentBinder != null
                            ? identityArgumentBinder.projectSchemaForModel(rawSchema)
                            : rawSchema;
            tools.add(
                    buildFunctionTool(
                            mcpTool.getFunctionName(),
                            mcpTool.getDescription() != null ? mcpTool.getDescription() : "",
                            schema));
        }

        // 3. 实时权限过滤后的启用 Skills
        List<SkillEntity> visibleSkills = skillService.listEnabledSkillsForUser(userId).stream()
                .filter(skill -> options.allowsSkill(skill.getId())).toList();
        if (!visibleSkills.isEmpty()) {
            Set<String> selectedSkillIds = extractSelectedSkillIds(run);
            StringBuilder skillHint = new StringBuilder("加载已启用技能的操作指南。可用技能: ");
            boolean hasPackage = false;
            boolean hasScripts = false;
            for (int i = 0; i < visibleSkills.size(); i++) {
                SkillEntity s = visibleSkills.get(i);
                if (i > 0) {
                    skillHint.append("；");
                }
                SkillVersionEntity ver = skillService.getVersionEntity(s.getCurrentVersionId());
                Map<String, Object> manifest = ver != null ? ver.getManifest() : null;
                String skillName = manifestString(manifest, "name", s.getSlug());
                String skillDesc = truncateHint(manifestString(manifest, "description", ""), 80);
                skillHint.append(s.getSlug()).append("（").append(skillName);
                if (!skillDesc.isBlank()) {
                    skillHint.append("：").append(skillDesc);
                }
                skillHint.append("）");
                if (selectedSkillIds.contains(s.getId())) {
                    skillHint.append("[项目默认/已选]");
                }
                if (SkillModels.FORMAT_PACKAGE.equals(s.getFormat())) {
                    hasPackage = true;
                    if (ver != null && !SkillModels.extractScripts(manifest).isEmpty()) {
                        hasScripts = true;
                    }
                }
            }
            tools.add(buildFunctionTool("skill_load", skillHint.toString(), SCHEMA_SKILL_LOAD));
            if (hasPackage) {
                tools.add(
                        buildFunctionTool(
                                "skill_read_resource",
                                "读取技能包内的模板或参考文件",
                                SCHEMA_SKILL_READ_RESOURCE));
            }
            if (hasScripts) {
                tools.add(
                        buildFunctionTool(
                                "skill_execute",
                                "执行已启用技能包中声明的脚本（支持 Python / Bash / Node.js）",
                                SCHEMA_SKILL_EXECUTE));
            }
        }

        // 4. 实时权限过滤后的启用 Subagents（受嵌套深度限制）
        int depth = run.getDepth() != null ? run.getDepth() : 0;
        if (depth < SubagentModels.MAX_SUBAGENT_DEPTH) {
            List<SubagentEntity> visibleSubagents =
                    subagentService.listEnabledSubagentsForUser(userId).stream()
                            .filter(agent -> options.allowsSubagent(agent.getId()))
                            .toList();
            if (!visibleSubagents.isEmpty()) {
                StringBuilder subHint =
                        new StringBuilder(
                                "委派任务给专业子智能体异步执行（可在同一轮中发起多个委派并发执行；单轮最多并发 "
                                        + SubagentModels.MAX_SUBAGENTS_PER_ROUND
                                        + " 个，单次任务累计最多 "
                                        + SubagentModels.MAX_SUBAGENTS_PER_RUN
                                        + " 个）。可用子智能体: ");
                for (int i = 0; i < visibleSubagents.size(); i++) {
                    SubagentEntity sa = visibleSubagents.get(i);
                    if (i > 0) {
                        subHint.append("；");
                    }
                    subHint.append(sa.getSlug()).append("（").append(sa.getName());
                    String subDesc = truncateHint(sa.getDescription(), 80);
                    if (!subDesc.isBlank()) {
                        subHint.append("：").append(subDesc);
                    }
                    subHint.append("）");
                }
                tools.add(
                        buildFunctionTool(
                                "dispatch_subagents",
                                subHint.toString(),
                                SCHEMA_DISPATCH_SUBAGENTS));
            }
            return tools;
        }

        // 子 Run 严格按 allowed_tool_ids 过滤可用工具，且始终屏蔽 dispatch_subagents
        return filterToolsForSubagent(run, tools, mcpModelToId);
    }

    /**
     * 单次完成工具元数据解析、审批判定与参数/权限校验，避免同一轮多次查询与重复解析。
     */
    @Override
    public ToolCallInspection inspectToolCall(RunEntity run, ToolExecutionContext context) {
        ValidatedCall validated = prepareAndValidateCall(run, context);
        return validated.error() != null
                ? ToolCallInspection.failed(
                        validated.toolId(),
                        validated.toolKind(),
                        validated.requiresApproval(),
                        validated.error())
                : ToolCallInspection.ok(
                        validated.toolId(),
                        validated.toolKind(),
                        validated.requiresApproval(),
                        validated.safeSkillProjection());
    }

    /**
     * 分发执行单次工具调用。
     */
    @Override
    public ToolExecutionResult executeToolCall(ToolExecutionContext context) {
        ValidatedCall validated = prepareAndValidateCall(null, context);
        if (validated.error() != null) {
            return validated.error();
        }
        String name = validated.normalizedName();
        Map<String, Object> args = validated.arguments();
        BuiltinToolSpec builtinSpec = validated.builtinSpec();
        if (context.options().interceptor() != null) {
            ToolInterceptTarget interceptTarget =
                    builtinSpec != null
                            ? ToolInterceptTarget.BUILTIN
                            : new ToolInterceptTarget(
                                    true,
                                    ToolModels.normalizeSideEffectLevel(
                                            validated.resolvedMcpTool() != null
                                                    ? validated
                                                            .resolvedMcpTool()
                                                            .getSideEffectLevel()
                                                    : null));
            try {
                ToolExecutionResult intercepted =
                        context.options()
                                .interceptor()
                                .intercept(name, args, interceptTarget);
                if (intercepted != null) {
                    return intercepted;
                }
            } catch (IllegalArgumentException ex) {
                String code =
                        ex.getMessage() != null && !ex.getMessage().isBlank()
                                ? ex.getMessage()
                                : "tool_interceptor_invalid";
                return ToolExecutionResult.error(code, "工具拦截规则配置无效。");
            }
        }

        // 1 & 2 & 3. 内置核心工具 / Skill 工具 / Subagent 占位路由
        if (builtinSpec != null) {
            if (builtinSpec.core()) {
                RunEntity run = validated.resolvedRun();
                SessionEntity session =
                        context.sessionId() != null && sessionMapper != null
                                ? sessionMapper.selectById(context.sessionId())
                                : null;
                // 保留 knowledgeBaseIds 的 null（未显式指定 -> 默认检索企业/部门库）与 []（显式跳过检索）语义
                BuiltinExecutionContext execCtx =
                        new BuiltinExecutionContext(
                                context.ownerId(),
                                context.sessionId(),
                                session != null ? session.getProjectId() : null,
                                run != null ? run.getKnowledgeBaseIds() : null,
                                run != null ? run.getEvalTrialId() : null,
                                context.options().retrieval());
                return executeBuiltinCoreWithRetry(name, execCtx, args);
            }
            return switch (builtinSpec.functionName()) {
                case "skill_load" -> executeSkillLoad(context.ownerId(), args);
                case "skill_read_resource" -> executeSkillReadResource(context.ownerId(), args);
                case "skill_execute" ->
                        executeSkillScript(
                                validated.resolvedRun(),
                                context,
                                validated.resolvedSkill(),
                                validated.resolvedSkillVersion(),
                                args);
                case SandboxModels.SANDBOX_EXECUTE_FUNCTION_NAME ->
                        executeSandboxTool(validated.resolvedRun(), context, args);
                case "dispatch_subagents" ->
                        ToolExecutionResult.error(
                                "subagent_async_dispatch_required",
                                "子智能体委派须由异步 RunExecutor 调度执行。");
                default ->
                        ToolExecutionResult.error(
                                "tool_unavailable", "内置工具路由未匹配: " + name);
            };
        }

        // 4. MCP 工具分发（复核服务状态并解密凭据）
        return executeMcpTool(validated.resolvedMcpTool(), args);
    }

    // =========================================================================
    // 统一参数校验与工具解析
    // =========================================================================

    private record ValidatedCall(
            String normalizedName,
            String toolId,
            String toolKind,
            boolean requiresApproval,
            BuiltinToolSpec builtinSpec,
            Map<String, Object> arguments,
            RunEntity resolvedRun,
            McpToolEntity resolvedMcpTool,
            SkillEntity resolvedSkill,
            SkillVersionEntity resolvedSkillVersion,
            Map<String, Object> safeSkillProjection,
            ToolExecutionResult error) {

        static ValidatedCall ok(
                String normalizedName,
                String toolId,
                String toolKind,
                boolean requiresApproval,
                BuiltinToolSpec builtinSpec,
                Map<String, Object> arguments,
                RunEntity resolvedRun,
                McpToolEntity resolvedMcpTool,
                SkillEntity resolvedSkill,
                SkillVersionEntity resolvedSkillVersion) {
            return ok(
                    normalizedName,
                    toolId,
                    toolKind,
                    requiresApproval,
                    builtinSpec,
                    arguments,
                    resolvedRun,
                    resolvedMcpTool,
                    resolvedSkill,
                    resolvedSkillVersion,
                    null);
        }

        static ValidatedCall ok(
                String normalizedName,
                String toolId,
                String toolKind,
                boolean requiresApproval,
                BuiltinToolSpec builtinSpec,
                Map<String, Object> arguments,
                RunEntity resolvedRun,
                McpToolEntity resolvedMcpTool,
                SkillEntity resolvedSkill,
                SkillVersionEntity resolvedSkillVersion,
                Map<String, Object> safeSkillProjection) {
            return new ValidatedCall(
                    normalizedName,
                    toolId,
                    toolKind,
                    requiresApproval,
                    builtinSpec,
                    arguments,
                    resolvedRun,
                    resolvedMcpTool,
                    resolvedSkill,
                    resolvedSkillVersion,
                    safeSkillProjection,
                    null);
        }

        static ValidatedCall failure(
                String toolId,
                String toolKind,
                boolean requiresApproval,
                RunEntity resolvedRun,
                ToolExecutionResult error) {
            return new ValidatedCall(
                    null,
                    toolId,
                    toolKind,
                    requiresApproval,
                    null,
                    Map.of(),
                    resolvedRun,
                    null,
                    null,
                    null,
                    null,
                    error);
        }
    }

    private ValidatedCall prepareAndValidateCall(
            RunEntity runOverride, ToolExecutionContext context) {
        if (context == null || context.toolName() == null || context.toolName().isBlank()) {
            return ValidatedCall.failure(
                    null,
                    "builtin",
                    false,
                    runOverride,
                    ToolExecutionResult.error("tool_unavailable", "工具名称无效。"));
        }
        String name = context.toolName().trim();
        RunEntity currentRun =
                runOverride != null
                        ? runOverride
                        : (context.runId() != null && runMapper != null
                                ? runMapper.selectById(context.runId())
                                : null);
        if (currentRun != null
                && runSnapshotService != null
                && currentRun.getModelSnapshot() == null) {
            runSnapshotService.hydrate(currentRun);
        }
        BuiltinToolSpec builtinSpec = BUILTIN_TOOLS_BY_KEY.get(name);
        boolean isSubagentRun =
                currentRun != null
                        && currentRun.getDepth() != null
                        && currentRun.getDepth() > 0;
        Set<String> subagentAllowedIds =
                isSubagentRun ? resolveSubagentAllowedToolIds(currentRun) : null;
        if (isSubagentRun && SubagentModels.FORBIDDEN_TOOL_IDS.contains(name)) {
            return ValidatedCall.failure(
                    builtinSpec != null ? builtinSpec.toolId() : null,
                    "builtin",
                    false,
                    currentRun,
                    ToolExecutionResult.error("subagent_tool_forbidden", "子智能体禁止嵌套委派。"));
        }

        if (builtinSpec != null) {
            String builtinId = builtinSpec.toolId();
            if (isSubagentRun && !isToolAllowedForSubagent(subagentAllowedIds, builtinId, name)) {
                return ValidatedCall.failure(
                        builtinId,
                        "builtin",
                        fallbackApprovalRequired(builtinSpec, context.ownerId()),
                        currentRun,
                        ToolExecutionResult.error(
                                "subagent_tool_forbidden",
                                "子智能体无权调用未授权工具: " + name));
            }
            ValidationResult validation =
                    argumentsValidator.parseAndValidate(
                            context.argumentsJson(), builtinSpec.schema());
            if (!validation.valid()) {
                return ValidatedCall.failure(
                        builtinId,
                        "builtin",
                        fallbackApprovalRequired(builtinSpec, context.ownerId()),
                        currentRun,
                        ToolExecutionResult.error(
                                "tool_arguments_invalid", validation.errorMessage()));
            }
            String functionName = builtinSpec.functionName();
            if ("skill_load".equals(functionName)
                    || "skill_read_resource".equals(functionName)
                    || "skill_execute".equals(functionName)) {
                return prepareSkillCall(
                        name, builtinId, builtinSpec, validation.arguments(), currentRun, context);
            }
            if (SandboxModels.SANDBOX_EXECUTE_FUNCTION_NAME.equals(functionName)) {
                boolean sandboxApproval = isSandboxRequiresApproval();
                if (!isSandboxToolEnabled()) {
                    return ValidatedCall.failure(
                            builtinId,
                            "builtin",
                            sandboxApproval,
                            currentRun,
                            ToolExecutionResult.error(
                                    "sandbox_isolation_required",
                                    "即时脚本执行仅在远程隔离沙盒可用时启用。"));
                }
                Object rawScript = validation.arguments().get("script");
                if (!(rawScript instanceof String script)
                        || script.isBlank()
                        || script.indexOf('\0') >= 0) {
                    return ValidatedCall.failure(
                            builtinId,
                            "builtin",
                            sandboxApproval,
                            currentRun,
                            ToolExecutionResult.error(
                                    "sandbox_script_invalid", "脚本内容无效或包含非法空字符。"));
                }
                return ValidatedCall.ok(
                        name,
                        builtinId,
                        "builtin",
                        sandboxApproval,
                        builtinSpec,
                        validation.arguments(),
                        currentRun,
                        null,
                        null,
                        null);
            }
            return ValidatedCall.ok(
                    name,
                    builtinId,
                    "builtin",
                    BuiltinToolExecutor.MEMORY_DELETE_TOOL_ID.equals(builtinId),
                    builtinSpec,
                    validation.arguments(),
                    currentRun,
                    null,
                    null,
                    null);
        }

        McpToolEntity mcpTool = findReadableEnabledMcpToolByFunctionName(context.ownerId(), name);
        String mcpToolId = mcpTool != null ? mcpTool.getId() : null;
        String toolKind = mcpTool != null ? "mcp" : "builtin";
        boolean mcpApproval = mcpTool != null && Boolean.TRUE.equals(mcpTool.getRequiresApproval());
        if (isSubagentRun && !isToolAllowedForSubagent(subagentAllowedIds, mcpToolId, name)) {
            return ValidatedCall.failure(
                    mcpToolId,
                    toolKind,
                    mcpApproval,
                    currentRun,
                    ToolExecutionResult.error(
                            "subagent_tool_forbidden", "子智能体无权调用未授权工具: " + name));
        }
        if (mcpTool == null || !context.options().allowsMcpServer(mcpTool.getServerId())) {
            return ValidatedCall.failure(
                    null,
                    "builtin",
                    false,
                    currentRun,
                    ToolExecutionResult.error("tool_unavailable", "MCP 工具不可用或无权访问。"));
        }
        Map<String, Object> mcpSchema =
                mcpTool.getInputSchemaJson() != null
                        ? mcpTool.getInputSchemaJson()
                        : Map.of("type", "object");
        String effectiveArgumentsJson = context.argumentsJson();
        if (identityArgumentBinder != null) {
            McpIdentityArgumentBinder.BindResult bindResult =
                    identityArgumentBinder.bindArgumentsJson(
                            context.runId(),
                            context.ownerId(),
                            mcpToolId,
                            mcpSchema,
                            effectiveArgumentsJson);
            if (!bindResult.ok()) {
                return ValidatedCall.failure(
                        mcpToolId,
                        "mcp",
                        mcpApproval,
                        currentRun,
                        ToolExecutionResult.error(
                                bindResult.errorCode(), bindResult.errorMessage()));
            }
            effectiveArgumentsJson = bindResult.effectiveArgumentsJson();
        }
        ValidationResult validation =
                argumentsValidator.parseAndValidate(effectiveArgumentsJson, mcpSchema);
        if (!validation.valid()) {
            return ValidatedCall.failure(
                    mcpToolId,
                    "mcp",
                    mcpApproval,
                    currentRun,
                    ToolExecutionResult.error(
                            "tool_arguments_invalid", validation.errorMessage()));
        }
        return ValidatedCall.ok(
                name,
                mcpToolId,
                "mcp",
                mcpApproval,
                null,
                validation.arguments(),
                currentRun,
                mcpTool,
                null,
                null);
    }

    private boolean fallbackApprovalRequired(BuiltinToolSpec spec, String ownerId) {
        if (spec.alwaysApprovalFree()) {
            return false;
        }
        if (BuiltinToolExecutor.MEMORY_DELETE_TOOL_ID.equals(spec.toolId())) {
            return true;
        }
        if (SandboxModels.SANDBOX_EXECUTE_FUNCTION_NAME.equals(spec.functionName())) {
            return isSandboxRequiresApproval();
        }
        if (ownerId == null) {
            return false;
        }
        return skillService.listEnabledSkillsForUser(ownerId).stream()
                .anyMatch(s -> Boolean.TRUE.equals(s.getScriptRequiresApproval()));
    }

    private boolean isSandboxToolEnabled() {
        return sandboxToolExecutor != null
                && sandboxToolExecutor.isAvailable()
                && (athenaProperties == null
                        || athenaProperties.getSandbox() == null
                        || athenaProperties.getSandbox().isToolEnabled());
    }

    private boolean isSandboxRequiresApproval() {
        return athenaProperties == null
                || athenaProperties.getSandbox() == null
                || athenaProperties.getSandbox().isToolRequiresApproval();
    }

    @SuppressWarnings("unchecked")
    private ValidatedCall prepareSkillCall(
            String name,
            String builtinId,
            BuiltinToolSpec builtinSpec,
            Map<String, Object> args,
            RunEntity currentRun,
            ToolExecutionContext context) {
        String functionName = builtinSpec.functionName();
        SkillEntity skill = resolveVisibleSkill(context.ownerId(), args);
        if (skill == null || !context.options().allowsSkill(skill.getId())) {
            return ValidatedCall.failure(
                    builtinId,
                    "builtin",
                    fallbackApprovalRequired(builtinSpec, context.ownerId()),
                    currentRun,
                    ToolExecutionResult.error("skill_not_found", "未找到可用的技能。"));
        }
        boolean skillApproval =
                "skill_execute".equals(functionName)
                        && Boolean.TRUE.equals(skill.getScriptRequiresApproval());
        SkillVersionEntity version = skillService.getVersionEntity(skill.getCurrentVersionId());
        if (version == null) {
            return ValidatedCall.failure(
                    builtinId,
                    "builtin",
                    skillApproval,
                    currentRun,
                    ToolExecutionResult.error("skill_not_found", "未找到可用的技能。"));
        }

        if ("skill_load".equals(functionName)) {
            List<Map<String, Object>> paramSummary =
                    List.of(Map.of("name", "slug", "label", "技能标识", "value", skill.getSlug()));
            Map<String, Object> projection =
                    buildSafeSkillProjection(
                            context.protocolToolCallId(),
                            skill,
                            version,
                            "技能操作指南",
                            "加载已启用技能的操作指南",
                            List.of(),
                            paramSummary,
                            0);
            return ValidatedCall.ok(
                    name,
                    builtinId,
                    "builtin",
                    false,
                    builtinSpec,
                    args,
                    currentRun,
                    null,
                    skill,
                    version,
                    projection);
        }

        if ("skill_read_resource".equals(functionName)) {
            String path = args.get("path") instanceof String s ? s.trim() : "";
            List<Map<String, Object>> paramSummary =
                    List.of(
                            Map.of("name", "slug", "label", "技能标识", "value", skill.getSlug()),
                            Map.of("name", "path", "label", "资源路径", "value", path));
            Map<String, Object> projection =
                    buildSafeSkillProjection(
                            context.protocolToolCallId(),
                            skill,
                            version,
                            path.isBlank() ? "技能资源" : path,
                            "读取技能包参考资源文件",
                            List.of(),
                            paramSummary,
                            0);
            return ValidatedCall.ok(
                    name,
                    builtinId,
                    "builtin",
                    false,
                    builtinSpec,
                    args,
                    currentRun,
                    null,
                    skill,
                    version,
                    projection);
        }

        String rawScriptPath = args.get("script_path") instanceof String s ? s : "";
        String scriptPath = rawScriptPath.trim();
        SkillModels.SkillScriptResponse matchedScript =
                SkillModels.extractScripts(version.getManifest()).stream()
                        .filter(s -> scriptPath.equals(s.path()))
                        .findFirst()
                        .orElse(null);
        if (matchedScript == null) {
            if (!isValidSkillScriptPath(scriptPath)) {
                return ValidatedCall.failure(
                        builtinId,
                        "builtin",
                        skillApproval,
                        currentRun,
                        ToolExecutionResult.error(
                                "skill_script_path_invalid", "技能脚本路径不合法。"));
            }
            return ValidatedCall.failure(
                    builtinId,
                    "builtin",
                    skillApproval,
                    currentRun,
                    ToolExecutionResult.error("skill_script_not_found", "未找到已声明的技能脚本。"));
        }

        Map<String, Object> scriptParams =
                args.get("parameters") instanceof Map<?, ?> m
                        ? (Map<String, Object>) m
                        : Map.of();
        if (matchedScript.parameters() != null && !matchedScript.parameters().isEmpty()) {
            ValidationResult scriptValidation =
                    argumentsValidator.validateMap(
                            scriptParams, matchedScript.parameters(), "parameters");
            if (!scriptValidation.valid()) {
                return ValidatedCall.failure(
                        builtinId,
                        "builtin",
                        skillApproval,
                        currentRun,
                        ToolExecutionResult.error(
                                "tool_arguments_invalid", scriptValidation.errorMessage()));
            }
        }

        SkillParamSummaryResult summaryResult =
                summarizeSkillScriptParameters(scriptParams, matchedScript.parameters());
        List<Map<String, Object>> inputFiles = resolveSafeInputFiles(currentRun);
        Map<String, Object> projection =
                buildSafeSkillProjection(
                        context.protocolToolCallId(),
                        skill,
                        version,
                        matchedScript.label(),
                        matchedScript.purpose(),
                        inputFiles,
                        summaryResult.items(),
                        summaryResult.hiddenCount());
        return ValidatedCall.ok(
                name,
                builtinId,
                "builtin",
                skillApproval,
                builtinSpec,
                args,
                currentRun,
                null,
                skill,
                version,
                projection);
    }

    private record SkillParamSummaryResult(
            List<Map<String, Object>> items, int hiddenCount) {}

    private SkillParamSummaryResult summarizeSkillScriptParameters(
            Map<String, Object> scriptParams, Map<String, Object> schema) {
        if (scriptParams == null || scriptParams.isEmpty()) {
            return new SkillParamSummaryResult(List.of(), 0);
        }
        Map<?, ?> props =
                schema != null && schema.get("properties") instanceof Map<?, ?> p ? p : Map.of();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map.Entry<?, ?> entry : props.entrySet()) {
            if (!(entry.getKey() instanceof String key) || !scriptParams.containsKey(key)) {
                continue;
            }
            String label = resolveSchemaFieldLabel(entry.getValue(), key);
            String formattedValue = formatSafeSkillParameterValue(scriptParams.get(key));
            items.add(Map.of("name", key, "label", label, "value", formattedValue));
        }
        int hiddenCount = 0;
        for (String key : scriptParams.keySet()) {
            if (!props.containsKey(key)) {
                hiddenCount++;
            }
        }
        return new SkillParamSummaryResult(List.copyOf(items), hiddenCount);
    }

    private String resolveSchemaFieldLabel(Object propSchemaObj, String fallbackKey) {
        if (propSchemaObj instanceof Map<?, ?> propSchema) {
            if (propSchema.get("title") instanceof String title && !title.isBlank()) {
                return title.trim();
            }
            if (propSchema.get("description") instanceof String desc && !desc.isBlank()) {
                return desc.trim().length() > 60 ? desc.trim().substring(0, 60) : desc.trim();
            }
        }
        return fallbackKey;
    }

    private String formatSafeSkillParameterValue(Object value) {
        if (value instanceof List<?> list) {
            return "共 " + list.size() + " 项";
        }
        if (value instanceof Map<?, ?> map) {
            return "共 " + map.size() + " 个字段";
        }
        return approvalFormatter.formatArgumentValue(value);
    }

    private List<Map<String, Object>> resolveSafeInputFiles(RunEntity currentRun) {
        if (currentRun == null
                || currentRun.getInputFileIds() == null
                || currentRun.getInputFileIds().isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (String fileId : currentRun.getInputFileIds()) {
            if (fileId == null || fileId.isBlank()) {
                continue;
            }
            SessionFileEntity file =
                    sessionFileMapper != null ? sessionFileMapper.selectById(fileId) : null;
            Map<String, Object> item = new LinkedHashMap<>();
            if (file != null && Objects.equals(file.getSessionId(), currentRun.getSessionId())) {
                item.put("file_id", file.getId());
                item.put("filename", file.getFilename());
                item.put("mime_type", file.getMimeType());
                item.put("size_bytes", file.getSizeBytes());
                item.put("available", true);
            } else {
                item.put("file_id", fileId);
                item.put("filename", fileId);
                item.put("mime_type", null);
                item.put("size_bytes", null);
                item.put("available", false);
            }
            items.add(Collections.unmodifiableMap(item));
        }
        return List.copyOf(items);
    }

    private Map<String, Object> buildSafeSkillProjection(
            String callId,
            SkillEntity skill,
            SkillVersionEntity version,
            String scriptLabel,
            String purpose,
            List<Map<String, Object>> inputFiles,
            List<Map<String, Object>> parameterSummary,
            int hiddenParameterCount) {
        String skillName = skill.getSlug();
        if (version.getManifest() != null
                && version.getManifest().get("name") instanceof String manifestName
                && !manifestName.isBlank()) {
            skillName = manifestName.trim();
        }
        String versionLabel =
                version.getLabel() != null && !version.getLabel().isBlank()
                        ? version.getLabel()
                        : "v" + (version.getOrdinal() != null ? version.getOrdinal() : 1);

        Map<String, Object> projection = new LinkedHashMap<>();
        projection.put("call_id", callId != null ? callId : "");
        projection.put("skill_id", skill.getId());
        projection.put("skill_name", skillName);
        projection.put("skill_version_id", version.getId());
        projection.put("skill_version_label", versionLabel);
        projection.put("script_label", scriptLabel != null ? scriptLabel : "");
        projection.put("purpose", purpose != null ? purpose : "");
        projection.put("input_files", inputFiles != null ? inputFiles : List.of());
        projection.put("parameter_summary", parameterSummary != null ? parameterSummary : List.of());
        projection.put("hidden_parameter_count", Math.max(0, hiddenParameterCount));
        projection.put("can_approve", true);
        projection.put("unavailable_reason", null);
        return Collections.unmodifiableMap(projection);
    }

    // =========================================================================
    // 内部分发实现
    // =========================================================================

    private ToolExecutionResult executeSkillLoad(String userId, Map<String, Object> args) {
        SkillEntity skill = resolveVisibleSkill(userId, args);
        if (skill == null) {
            return ToolExecutionResult.error("skill_not_found", "未找到可用的技能。");
        }
        SkillVersionEntity version = skillService.getVersionEntity(skill.getCurrentVersionId());
        String guide = skillScriptExecutor.loadSkillGuide(skill, version);
        String enrichedGuide = appendSkillPackageManifest(guide, version);
        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("status", "ok");
        outcome.put("skill_id", skill.getId());
        outcome.put("slug", skill.getSlug());
        outcome.put("summary", "已加载技能指南: " + skill.getSlug());
        outcome.put("truncated", false);
        return ToolExecutionResult.ok(enrichedGuide, outcome);
    }

    /** 为技能正文附加包内参考资源清单及可执行脚本参数 Schema，无附加项时原样返回。 */
    private String appendSkillPackageManifest(String guide, SkillVersionEntity version) {
        if (version == null || version.getManifest() == null) {
            return guide;
        }
        List<SkillModels.SkillPackageResourceResponse> resources = new ArrayList<>();
        for (SkillModels.SkillPackageResourceResponse f :
                SkillModels.extractFiles(version.getManifest())) {
            if (f.path() != null && !"SKILL.md".equals(f.path())) {
                resources.add(f);
            }
        }
        List<SkillModels.SkillScriptResponse> scripts =
                SkillModels.extractScripts(version.getManifest());
        if (resources.isEmpty() && scripts.isEmpty()) {
            return guide;
        }
        StringBuilder sb = new StringBuilder(guide != null ? guide : "");
        if (!resources.isEmpty()) {
            sb.append("\n\n## 技能包内参考资源\n");
            for (SkillModels.SkillPackageResourceResponse r : resources) {
                sb.append("- ").append(r.path());
                if (!r.text()) {
                    sb.append(" [非文本]");
                }
                sb.append('\n');
            }
        }
        if (!scripts.isEmpty()) {
            sb.append("\n\n## 技能包可执行脚本与参数 Schema\n");
            sb.append("调用 `skill_execute` 时必须严格按各脚本的 `parameters` JSON Schema 传参（不得臆造或遗漏必填字段）：\n");
            for (SkillModels.SkillScriptResponse s : scripts) {
                sb.append("- `").append(s.path()).append("`");
                if (s.label() != null && !s.label().isBlank()) {
                    sb.append("（").append(s.label().trim()).append("）");
                }
                if (s.purpose() != null && !s.purpose().isBlank()) {
                    sb.append("：").append(s.purpose().trim());
                }
                sb.append('\n');
                Map<String, Object> schema = s.parameters();
                if (schema != null && !schema.isEmpty()) {
                    try {
                        sb.append("  parameters Schema: ")
                                .append(JSON_MAPPER.writeValueAsString(schema))
                                .append('\n');
                    } catch (Exception ignored) {
                        sb.append("  parameters Schema: ").append(schema).append('\n');
                    }
                }
            }
        }
        return sb.toString();
    }

    private static Set<String> extractSelectedSkillIds(RunEntity run) {
        if (run == null
                || run.getSkillSnapshot() == null
                || run.getSkillSnapshot().selectedSkillIds() == null
                || run.getSkillSnapshot().selectedSkillIds().isEmpty()) {
            return Set.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (String item : run.getSkillSnapshot().selectedSkillIds()) {
            if (item != null && !item.isBlank()) {
                ids.add(item.trim());
            }
        }
        return Set.copyOf(ids);
    }

    private static String manifestString(
            Map<String, Object> manifest, String key, String fallback) {
        if (manifest == null) {
            return fallback;
        }
        Object raw = manifest.get(key);
        if (raw instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        return fallback;
    }

    private static String truncateHint(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        String normalized = text.replace('\n', ' ').replace('\r', ' ').trim();
        if (normalized.length() <= maxLen) {
            return normalized;
        }
        return normalized.substring(0, maxLen) + "...";
    }

    private ToolExecutionResult executeSkillReadResource(String userId, Map<String, Object> args) {
        SkillEntity skill = resolveVisibleSkill(userId, args);
        if (skill == null) {
            return ToolExecutionResult.error("skill_not_found", "未找到可用的技能。");
        }
        String path = args.get("path") instanceof String s ? s : "";
        SkillVersionEntity version = skillService.getVersionEntity(skill.getCurrentVersionId());
        try {
            String content = skillScriptExecutor.readSkillResource(skill, version, path);
            Map<String, Object> outcome = new LinkedHashMap<>();
            outcome.put("status", "ok");
            outcome.put("skill_id", skill.getId());
            outcome.put("path", path);
            outcome.put("summary", "已读取技能资源: " + path);
            outcome.put("truncated", false);
            return ToolExecutionResult.ok(content, outcome);
        } catch (DomainException e) {
            return ToolExecutionResult.error(e.getCode(), "读取技能资源失败。");
        }
    }

    @SuppressWarnings("unchecked")
    private ToolExecutionResult executeSkillScript(
            RunEntity resolvedRun,
            ToolExecutionContext context,
            SkillEntity resolvedSkill,
            SkillVersionEntity resolvedVersion,
            Map<String, Object> args) {
        SkillEntity skill =
                resolvedSkill != null ? resolvedSkill : resolveVisibleSkill(context.ownerId(), args);
        if (skill == null) {
            return ToolExecutionResult.error("skill_not_found", "未找到可用的技能。");
        }
        String scriptPath = args.get("script_path") instanceof String s ? s.trim() : "";
        Map<String, Object> params =
                args.get("parameters") instanceof Map<?, ?> m
                        ? (Map<String, Object>) m
                        : Map.of();
        SkillVersionEntity version =
                resolvedVersion != null
                        ? resolvedVersion
                        : skillService.getVersionEntity(skill.getCurrentVersionId());
        List<String> inputFiles =
                resolvedRun != null && resolvedRun.getInputFileIds() != null
                        ? resolvedRun.getInputFileIds()
                        : List.of();
        try {
            ScriptExecutionOutcome execOutcome =
                    skillScriptExecutor.executeScript(
                            context.runId(),
                            context.sessionId(),
                            context.toolCallRecordId(),
                            skill,
                            version,
                            scriptPath,
                            params,
                            inputFiles,
                            context.ownerId());
            if (!execOutcome.success()) {
                return ToolExecutionResult.error(
                        execOutcome.errorCode(),
                        execOutcome.outputText().isBlank()
                                ? "技能脚本执行失败。"
                                : execOutcome.outputText());
            }
            List<SavedArtifactInfo> artifacts =
                    execOutcome.artifacts() != null ? execOutcome.artifacts() : List.of();
            String outputText = appendSkillArtifactsSummary(execOutcome.outputText(), artifacts);
            Map<String, Object> outcome = new LinkedHashMap<>();
            outcome.put("status", "ok");
            outcome.put("execution_id", execOutcome.executionId());
            outcome.put("skill_id", skill.getId());
            outcome.put("script_path", scriptPath);
            outcome.put("artifacts", artifacts.stream().map(SavedArtifactInfo::toMap).toList());
            outcome.put("summary", "技能脚本执行成功");
            outcome.put("truncated", false);
            return ToolExecutionResult.ok(outputText, outcome);
        } catch (DomainException e) {
            return ToolExecutionResult.error(e.getCode(), "技能脚本执行失败。");
        }
    }

    private ToolExecutionResult executeSandboxTool(
            RunEntity resolvedRun, ToolExecutionContext context, Map<String, Object> args) {
        if (!isSandboxToolEnabled()) {
            return ToolExecutionResult.error(
                    "sandbox_isolation_required", "即时脚本执行仅在远程隔离沙盒可用时启用。");
        }
        return sandboxToolExecutor.execute(resolvedRun, context, args);
    }

    private static String appendSkillArtifactsSummary(
            String rawOutput, List<SavedArtifactInfo> artifacts) {
        String safe = rawOutput != null ? rawOutput : "";
        if (artifacts == null || artifacts.isEmpty()) {
            return safe;
        }
        StringBuilder sb = new StringBuilder(safe);
        if (!safe.isEmpty() && !safe.endsWith("\n")) {
            sb.append('\n');
        }
        sb.append("[技能脚本产出文件已保存至会话文件]\n");
        for (SavedArtifactInfo art : artifacts) {
            sb.append("- ")
                    .append(art.filename())
                    .append(" (file_id=")
                    .append(art.fileId())
                    .append(", size_bytes=")
                    .append(art.sizeBytes())
                    .append(")\n");
        }
        return sb.toString();
    }

    private ToolExecutionResult executeBuiltinCoreWithRetry(
            String name, BuiltinExecutionContext execCtx, Map<String, Object> args) {
        ToolRetryPolicy policy = this.retryPolicy != null ? this.retryPolicy : ToolRetryPolicy.defaults();
        boolean allowRetry = policy.isRetryableReadOnlyBuiltin(name);
        int maxAttempts = allowRetry ? 1 + policy.maxRetries() : 1;
        long deadlineNanos = System.nanoTime() + policy.totalTimeoutMs() * 1_000_000L;

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            try {
                BuiltinToolOutcome outcome = builtinToolExecutor.execute(name, execCtx, args);
                ToolExecutionResult converted = convertBuiltinOutcome(outcome);
                if (converted.success()) {
                    return withRetryMetadata(converted, attempt + 1, false);
                }
                boolean transientErr = policy.isTransientErrorCode(converted.errorCode());
                long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
                if (allowRetry && transientErr && attempt < maxAttempts - 1 && remainingMs > 0L) {
                    long backoffMs = policy.computeBackoffMs(attempt, remainingMs);
                    if (!sleepBackoff(backoffMs)) {
                        return withRetryMetadata(converted, attempt + 1, true);
                    }
                    continue;
                }
                return withRetryMetadata(converted, attempt + 1, transientErr);
            } catch (RuntimeException ex) {
                boolean transientEx = policy.isTransientException(ex);
                long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
                if (allowRetry && transientEx && attempt < maxAttempts - 1 && remainingMs > 0L) {
                    long backoffMs = policy.computeBackoffMs(attempt, remainingMs);
                    if (sleepBackoff(backoffMs)) {
                        continue;
                    }
                }
                if (transientEx) {
                    return withRetryMetadata(
                            ToolExecutionResult.error("tool_transient_error", "只读检索工具临时不可用，请稍后重试。"),
                            attempt + 1,
                            true);
                }
                throw ex;
            }
        }
        return withRetryMetadata(
                ToolExecutionResult.error("tool_transient_error", "只读检索工具临时不可用，请稍后重试。"),
                maxAttempts,
                true);
    }

    private ToolExecutionResult executeMcpTool(McpToolEntity tool, Map<String, Object> args) {
        if (tool == null) {
            return ToolExecutionResult.error("tool_unavailable", "MCP 工具不可用或无权访问。");
        }
        McpServerEntity server = mcpServerMapper.selectById(tool.getServerId());
        if (server == null || !Boolean.TRUE.equals(server.getEnabled()) || server.getDeletedAt() != null) {
            return ToolExecutionResult.error("tool_unavailable", "MCP 服务已停用。");
        }

        McpServerConfig config;
        Map<String, String> secrets;
        try {
            config = server.requireConfig();
            secrets = mcpService.decryptServerSecrets(server);
        } catch (DomainException e) {
            return withRetryMetadata(
                    ToolExecutionResult.error(e.getCode(), "MCP 工具调用失败。"), 1, false);
        } catch (Exception e) {
            return withRetryMetadata(
                    ToolExecutionResult.error("mcp_call_failed", "MCP 工具调用失败。"), 1, false);
        }

        ToolRetryPolicy policy = this.retryPolicy != null ? this.retryPolicy : ToolRetryPolicy.defaults();
        boolean allowRetry = policy.isRetryableMcpTool(tool);
        int maxAttempts = allowRetry ? 1 + policy.maxRetries() : 1;
        long deadlineNanos = System.nanoTime() + policy.totalTimeoutMs() * 1_000_000L;

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
            Duration callTimeout =
                    allowRetry
                            ? Duration.ofMillis(
                                    Math.min(DEFAULT_MCP_TIMEOUT.toMillis(), Math.max(100L, remainingMs)))
                            : DEFAULT_MCP_TIMEOUT;
            try {
                JsonNode resultNode =
                        mcpTransportClient.callTool(
                                config,
                                secrets,
                                tool.getRemoteName(),
                                args,
                                callTimeout);

                String textOutput = extractMcpTextOutput(resultNode);
                if (resultNode != null && resultNode.path("isError").asBoolean(false)) {
                    String errMsg = textOutput.isBlank() ? "MCP 工具返回业务错误。" : textOutput;
                    return withRetryMetadata(
                            ToolExecutionResult.error("mcp_tool_error", errMsg),
                            attempt + 1,
                            false);
                }
                Map<String, Object> outcomeData = new LinkedHashMap<>();
                outcomeData.put("status", "ok");
                outcomeData.put("text", textOutput);
                if (resultNode != null && resultNode.has("structuredContent")
                        && resultNode.get("structuredContent").isObject()) {
                    outcomeData.put(
                            "structured",
                            JSON_MAPPER.convertValue(
                                    resultNode.get("structuredContent"), new TypeReference<>() {}));
                }
                Map<String, String> resultLabels =
                        tool.getResultLabelsJson() != null ? tool.getResultLabelsJson() : Map.of();
                List<FormattedToolArgument> formattedResults =
                        approvalFormatter.projectWhitelistedResults(outcomeData, resultLabels);
                outcomeData.put("formatted_results", formattedResults);
                outcomeData.put(
                        "summary",
                        textOutput.length() > 300 ? textOutput.substring(0, 300) : textOutput);
                outcomeData.put("truncated", false);
                return withRetryMetadata(ToolExecutionResult.ok(textOutput, outcomeData), attempt + 1, false);
            } catch (DomainException e) {
                boolean transientErr =
                        policy.isTransientException(e) || policy.isTransientErrorCode(e.getCode());
                long afterMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
                if (allowRetry && transientErr && attempt < maxAttempts - 1 && afterMs > 0L) {
                    long backoffMs = policy.computeBackoffMs(attempt, afterMs);
                    if (!sleepBackoff(backoffMs)) {
                        return withRetryMetadata(
                                ToolExecutionResult.error(e.getCode(), "MCP 工具调用失败。"),
                                attempt + 1,
                                true);
                    }
                    continue;
                }
                return withRetryMetadata(
                        ToolExecutionResult.error(e.getCode(), "MCP 工具调用失败。"),
                        attempt + 1,
                        transientErr);
            } catch (Exception e) {
                boolean transientErr = policy.isTransientException(e);
                long afterMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
                if (allowRetry && transientErr && attempt < maxAttempts - 1 && afterMs > 0L) {
                    long backoffMs = policy.computeBackoffMs(attempt, afterMs);
                    if (!sleepBackoff(backoffMs)) {
                        return withRetryMetadata(
                                ToolExecutionResult.error("mcp_tool_transient_failed", "MCP 工具调用失败。"),
                                attempt + 1,
                                true);
                    }
                    continue;
                }
                return withRetryMetadata(
                        ToolExecutionResult.error(
                                transientErr ? "mcp_tool_transient_failed" : "mcp_call_failed",
                                "MCP 工具调用失败。"),
                        attempt + 1,
                        transientErr);
            }
        }
        return withRetryMetadata(
                ToolExecutionResult.error("mcp_tool_transient_failed", "MCP 工具调用失败。"),
                maxAttempts,
                true);
    }

    private boolean sleepBackoff(long millis) {
        if (millis <= 0L) {
            return true;
        }
        try {
            sleeper.sleep(millis);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static ToolExecutionResult withRetryMetadata(
            ToolExecutionResult result, int attempts, boolean retryable) {
        return new ToolExecutionResult(
                result.success(),
                result.outputText(),
                result.errorCode(),
                ToolRetryPolicy.enrichOutcomeWithRetryMetadata(
                        result.outcome(), attempts, retryable, false),
                result.mocked());
    }

    // =========================================================================
    // 辅助查询与转换
    // =========================================================================

    private List<Map<String, Object>> filterToolsForSubagent(
            RunEntity run, List<Map<String, Object>> tools, Map<String, String> mcpModelToId) {
        Set<String> allowedIds = resolveSubagentAllowedToolIds(run);
        if (allowedIds.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> filtered = new ArrayList<>();
        for (Map<String, Object> t : tools) {
            Object fn = t.get("function");
            if (!(fn instanceof Map<?, ?> m)) {
                continue;
            }
            Object nObj = m.get("name");
            if (!(nObj instanceof String functionName)) {
                continue;
            }
            BuiltinToolSpec builtinSpec = BUILTIN_TOOLS_BY_KEY.get(functionName);
            String toolId = builtinSpec != null ? builtinSpec.toolId() : mcpModelToId.get(functionName);
            if (isToolAllowedForSubagent(allowedIds, toolId, functionName)) {
                filtered.add(t);
            }
        }
        return filtered;
    }

    private Set<String> resolveSubagentAllowedToolIds(RunEntity run) {
        if (run == null
                || run.getToolSnapshot() == null
                || run.getToolSnapshot().allowedToolIds() == null) {
            return Set.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (String item : run.getToolSnapshot().allowedToolIds()) {
            if (item != null && !item.isBlank()) {
                ids.add(item.trim());
            }
        }
        return Set.copyOf(ids);
    }

    private static boolean isToolAllowedForSubagent(
            Set<String> allowedIds, String toolId, String functionName) {
        if (allowedIds == null || allowedIds.isEmpty()) {
            return false;
        }
        if (SubagentModels.FORBIDDEN_TOOL_IDS.contains(toolId)
                || SubagentModels.FORBIDDEN_TOOL_IDS.contains(functionName)) {
            return false;
        }
        return toolId != null && allowedIds.contains(toolId);
    }

    private List<McpToolEntity> listReadableEnabledMcpTools(String userId) {
        List<McpServerEntity> servers =
                mcpServerMapper.selectList(
                        new LambdaQueryWrapper<McpServerEntity>()
                                .eq(McpServerEntity::getEnabled, true)
                                .isNull(McpServerEntity::getDeletedAt));
        if (servers.isEmpty()) {
            return List.of();
        }
        List<ResourceAccessTarget> candidates =
                servers.stream().map(McpServerEntity::toAccessTarget).toList();
        List<ResourceAccessTarget> readable =
                accessPolicyService.filterReadableTargets(
                        userId, ResourceType.MCP_SERVER, candidates);
        if (readable.isEmpty()) {
            return List.of();
        }
        List<String> serverIds = readable.stream().map(ResourceAccessTarget::resourceId).toList();
        return mcpToolMapper.selectList(
                new LambdaQueryWrapper<McpToolEntity>()
                        .in(McpToolEntity::getServerId, serverIds)
                        .orderByAsc(McpToolEntity::getFunctionName));
    }

    private McpToolEntity findReadableEnabledMcpToolByFunctionName(String userId, String functionName) {
        McpToolEntity tool = mcpToolMapper.selectByFunctionName(functionName);
        if (tool == null) {
            return null;
        }
        McpServerEntity server = mcpServerMapper.selectById(tool.getServerId());
        if (server == null || server.getDeletedAt() != null || !Boolean.TRUE.equals(server.getEnabled())) {
            return null;
        }
        return accessPolicyService.canReadTarget(userId, server.toAccessTarget()) ? tool : null;
    }

    private SkillEntity resolveVisibleSkill(String userId, Map<String, Object> args) {
        String slug = args.get("slug") instanceof String s ? s.trim() : "";
        String skillId = args.get("skill_id") instanceof String s ? s.trim() : "";
        return skillService.listEnabledSkillsForUser(userId).stream()
                .filter(
                        s ->
                                (!skillId.isEmpty() && Objects.equals(s.getId(), skillId))
                                        || (!slug.isEmpty() && Objects.equals(s.getSlug(), slug)))
                .findFirst()
                .orElse(null);
    }

    private static boolean isValidSkillScriptPath(String path) {
        return SandboxModels.isSupportedScriptPath(path);
    }

    private static ToolExecutionResult convertBuiltinOutcome(BuiltinToolOutcome outcome) {
        if ("ok".equals(outcome.status())) {
            String outputText;
            try {
                outputText = JSON_MAPPER.writeValueAsString(outcome.data());
            } catch (Exception e) {
                outputText = outcome.message();
            }
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("status", "ok");
            map.put("code", outcome.code());
            map.put("summary", outcome.message());
            map.put("data", outcome.data());
            map.put("truncated", false);
            return ToolExecutionResult.ok(outputText, map);
        }
        return ToolExecutionResult.error(outcome.code(), outcome.message());
    }

    private static Map<String, Object> buildFunctionTool(
            String name, String description, Map<String, Object> parameters) {
        Map<String, Object> fn = new LinkedHashMap<>();
        fn.put("name", name);
        fn.put("description", description);
        fn.put("parameters", parameters);
        return Map.of("type", "function", "function", fn);
    }

    private static String extractMcpTextOutput(JsonNode resultNode) {
        if (resultNode == null) {
            return "";
        }
        JsonNode contentNode = resultNode.get("content");
        if (contentNode != null && contentNode.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode item : contentNode) {
                if (item.has("text") && item.get("text").isTextual()) {
                    if (!sb.isEmpty()) {
                        sb.append('\n');
                    }
                    sb.append(item.get("text").asText());
                }
            }
            if (!sb.isEmpty()) {
                return sb.toString();
            }
        }
        return resultNode.toString();
    }
}
