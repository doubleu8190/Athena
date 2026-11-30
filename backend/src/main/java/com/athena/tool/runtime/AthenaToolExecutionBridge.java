package com.athena.tool.runtime;

import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.model.ResourceType;
import com.athena.access.model.VisibilityScope;
import com.athena.mcp.model.McpModels;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.service.McpService;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.mcp.client.McpTransportClient;
import com.athena.run.entity.RunEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.worker.ToolExecutionBridge;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.model.SkillModels;
import com.athena.skill.runtime.SkillScriptExecutor;
import com.athena.skill.runtime.SkillScriptExecutor.ScriptExecutionOutcome;
import com.athena.skill.service.SkillService;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.subagent.runtime.SubagentDispatcher;
import com.athena.subagent.runtime.SubagentDispatcher.SubagentToolCandidate;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.model.SubagentModels;
import com.athena.subagent.service.SubagentService;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinToolOutcome;
import com.athena.tool.model.ToolModels.FormattedToolArgument;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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

    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final Duration DEFAULT_MCP_TIMEOUT = Duration.ofSeconds(30);

    private final BuiltinToolExecutor builtinToolExecutor;
    private final McpServerMapper mcpServerMapper;
    private final McpToolMapper mcpToolMapper;
    private final McpService mcpService;
    private final McpTransportClient mcpTransportClient;
    private final SkillService skillService;
    private final SkillScriptExecutor skillScriptExecutor;
    private final SubagentService subagentService;
    private final SubagentDispatcher subagentDispatcher;
    private final AccessPolicyService accessPolicyService;
    private final ToolApprovalFormatter approvalFormatter;
    private final RunMapper runMapper;
    private final SessionMapper sessionMapper;

    public AthenaToolExecutionBridge(
            BuiltinToolExecutor builtinToolExecutor,
            McpServerMapper mcpServerMapper,
            McpToolMapper mcpToolMapper,
            McpService mcpService,
            McpTransportClient mcpTransportClient,
            SkillService skillService,
            SkillScriptExecutor skillScriptExecutor,
            SubagentService subagentService,
            SubagentDispatcher subagentDispatcher,
            AccessPolicyService accessPolicyService,
            ToolApprovalFormatter approvalFormatter,
            RunMapper runMapper) {
        this(
                builtinToolExecutor,
                mcpServerMapper,
                mcpToolMapper,
                mcpService,
                mcpTransportClient,
                skillService,
                skillScriptExecutor,
                subagentService,
                subagentDispatcher,
                accessPolicyService,
                approvalFormatter,
                runMapper,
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
            SubagentDispatcher subagentDispatcher,
            AccessPolicyService accessPolicyService,
            ToolApprovalFormatter approvalFormatter,
            RunMapper runMapper,
            Optional<SessionMapper> sessionMapper) {
        this.builtinToolExecutor = builtinToolExecutor;
        this.mcpServerMapper = mcpServerMapper;
        this.mcpToolMapper = mcpToolMapper;
        this.mcpService = mcpService;
        this.mcpTransportClient = mcpTransportClient;
        this.skillService = skillService;
        this.skillScriptExecutor = skillScriptExecutor;
        this.subagentService = subagentService;
        this.subagentDispatcher = subagentDispatcher;
        this.accessPolicyService = accessPolicyService;
        this.approvalFormatter = approvalFormatter;
        this.runMapper = runMapper;
        this.sessionMapper = sessionMapper != null ? sessionMapper.orElse(null) : null;
    }

    /**
     * 为当前 Run 实时聚合并过滤可用工具定义列表（内置 + 权限内 MCP + 权限内 Skills + 权限内 Subagents）。
     */
    @Override
    public List<Map<String, Object>> listToolsForRun(RunEntity run) {
        if (run == null || run.getOwnerId() == null || run.getOwnerId().isBlank()) {
            return List.of();
        }
        String userId = run.getOwnerId();
        List<Map<String, Object>> tools = new ArrayList<>();

        // 1. 内置核心工具
        tools.add(
                buildFunctionTool(
                        "save_user_memory",
                        "记录用户的长期偏好与工作上下文",
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of(
                                        "content",
                                        Map.of("type", "string", "description", "偏好内容")),
                                "required",
                                List.of("content"))));
        tools.add(
                buildFunctionTool(
                        "list_session_files",
                        "列出当前会话上传的文件清单",
                        Map.of("type", "object", "properties", Map.of())));
        tools.add(
                buildFunctionTool(
                        "read_session_file",
                        "读取当前会话中指定文本文件的内容",
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of(
                                        "file_id",
                                        Map.of("type", "string", "description", "会话文件 ID")),
                                "required",
                                List.of("file_id"))));
        tools.add(
                buildFunctionTool(
                        "knowledge_search",
                        "检索当前会话关联的企业知识库文档片段",
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of(
                                        "query",
                                        Map.of("type", "string", "description", "检索关键词或问题")),
                                "required",
                                List.of("query"))));

        // 2. 实时权限过滤后的启用 MCP 工具
        for (McpToolEntity mcpTool : listReadableEnabledMcpTools(userId)) {
            Map<String, Object> schema =
                    mcpTool.getInputSchemaJson() != null
                            ? mcpTool.getInputSchemaJson()
                            : Map.of("type", "object", "properties", Map.of());
            tools.add(
                    buildFunctionTool(
                            mcpTool.getModelName(),
                            mcpTool.getDescription() != null ? mcpTool.getDescription() : "",
                            schema));
        }

        // 3. 实时权限过滤后的启用 Skills
        List<SkillEntity> visibleSkills = skillService.listEnabledSkillsForUser(userId);
        if (!visibleSkills.isEmpty()) {
            StringBuilder skillHint = new StringBuilder("加载已启用技能的操作指南。可用技能: ");
            boolean hasPackage = false;
            boolean hasScripts = false;
            for (int i = 0; i < visibleSkills.size(); i++) {
                SkillEntity s = visibleSkills.get(i);
                if (i > 0) {
                    skillHint.append(", ");
                }
                skillHint.append(s.getSlug());
                if (SkillModels.FORMAT_PACKAGE.equals(s.getFormat())) {
                    hasPackage = true;
                    SkillVersionEntity ver = skillService.getVersionEntity(s.getCurrentVersionId());
                    if (ver != null && !SkillModels.extractScripts(ver.getManifest()).isEmpty()) {
                        hasScripts = true;
                    }
                }
            }
            tools.add(
                    buildFunctionTool(
                            "skill_load",
                            skillHint.toString(),
                            Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    Map.of(
                                            "slug",
                                            Map.of("type", "string", "description", "技能 slug")),
                                    "required",
                                    List.of("slug"))));
            if (hasPackage) {
                tools.add(
                        buildFunctionTool(
                                "skill_read_resource",
                                "读取技能包内的模板或参考文件",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "slug",
                                                Map.of("type", "string"),
                                                "path",
                                                Map.of("type", "string")),
                                        "required",
                                        List.of("slug", "path"))));
            }
            if (hasScripts) {
                tools.add(
                        buildFunctionTool(
                                "skill_execute",
                                "执行已启用技能包中声明的 Python 脚本",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "slug",
                                                Map.of("type", "string"),
                                                "script_path",
                                                Map.of("type", "string"),
                                                "parameters",
                                                Map.of("type", "object")),
                                        "required",
                                        List.of("slug", "script_path"))));
            }
        }

        // 4. 实时权限过滤后的启用 Subagents（受嵌套深度限制）
        int depth = run.getDepth() != null ? run.getDepth() : 0;
        if (depth < SubagentModels.MAX_SUBAGENT_DEPTH) {
            List<SubagentEntity> visibleSubagents =
                    subagentService.listEnabledSubagentsForUser(userId);
            if (!visibleSubagents.isEmpty()) {
                StringBuilder subHint = new StringBuilder("委派任务给专业子智能体执行。可用子智能体: ");
                for (int i = 0; i < visibleSubagents.size(); i++) {
                    SubagentEntity sa = visibleSubagents.get(i);
                    if (i > 0) {
                        subHint.append(", ");
                    }
                    subHint.append(sa.getSlug()).append("(").append(sa.getName()).append(")");
                }
                tools.add(
                        buildFunctionTool(
                                "dispatch_subagents",
                                subHint.toString(),
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "subagent_slug",
                                                Map.of("type", "string"),
                                                "task",
                                                Map.of("type", "string")),
                                        "required",
                                        List.of("subagent_slug", "task"))));
            }
        }

        return tools;
    }

    @Override
    public ToolMetadata resolveToolMetadata(RunEntity run, String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return new ToolMetadata(null, "builtin");
        }
        String name = toolName.trim();
        String builtinId = mapBuiltinToolId(name);
        if (builtinId != null) {
            return new ToolMetadata(builtinId, "builtin");
        }
        if (run != null && run.getOwnerId() != null) {
            McpToolEntity mcpTool = findReadableEnabledMcpToolByModelName(run.getOwnerId(), name);
            if (mcpTool != null) {
                return new ToolMetadata(mcpTool.getId(), "mcp");
            }
        }
        return new ToolMetadata(null, "builtin");
    }

    /**
     * 判定指定工具是否需要人工审批（内置工具免审批，MCP 工具读取 mcp_tools.requires_approval）。
     */
    @Override
    public boolean requiresApproval(RunEntity run, String toolName) {
        if (run == null || toolName == null || toolName.isBlank()) {
            return false;
        }
        String name = toolName.trim();
        if (isAlwaysApprovalFreeBuiltin(name)) {
            return false;
        }
        if ("skill_execute".equals(name) || SkillModels.SKILL_EXECUTE_TOOL_ID.equals(name)) {
            return skillService.listEnabledSkillsForUser(run.getOwnerId()).stream()
                    .anyMatch(s -> Boolean.TRUE.equals(s.getScriptRequiresApproval()));
        }
        McpToolEntity mcpTool = findReadableEnabledMcpToolByModelName(run.getOwnerId(), name);
        return mcpTool != null && Boolean.TRUE.equals(mcpTool.getRequiresApproval());
    }

    /**
     * 分发执行单次工具调用。
     */
    @Override
    public ToolExecutionResult executeToolCall(ToolExecutionContext context) {
        if (context == null || context.toolName() == null || context.toolName().isBlank()) {
            return ToolExecutionResult.error("tool_unavailable", "工具名称无效。");
        }
        Map<String, Object> args = parseArguments(context.argumentsJson());
        String name = context.toolName().trim();

        // 1. 内置工具分发
        if (isBuiltinCoreTool(name)) {
            RunEntity run =
                    context.runId() != null ? runMapper.selectById(context.runId()) : null;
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
                            run != null ? run.getKnowledgeBaseIds() : null);
            BuiltinToolOutcome outcome = builtinToolExecutor.execute(name, execCtx, args);
            return convertBuiltinOutcome(outcome);
        }

        // 2. Skill 工具分发
        if ("skill_load".equals(name) || SkillModels.SKILL_LOAD_TOOL_ID.equals(name)) {
            return executeSkillLoad(context.ownerId(), args);
        }
        if ("skill_read_resource".equals(name)
                || SkillModels.SKILL_READ_RESOURCE_TOOL_ID.equals(name)) {
            return executeSkillReadResource(context.ownerId(), args);
        }
        if ("skill_execute".equals(name) || SkillModels.SKILL_EXECUTE_TOOL_ID.equals(name)) {
            return executeSkillScript(context, args);
        }

        // 3. Subagent 委派分发
        if ("dispatch_subagents".equals(name)
                || SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID.equals(name)) {
            return executeSubagentDispatch(context, args);
        }

        // 4. MCP 工具分发（实时复核权限并解密凭据）
        return executeMcpTool(context.ownerId(), name, args);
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
        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("status", "succeeded");
        outcome.put("skill_id", skill.getId());
        outcome.put("slug", skill.getSlug());
        outcome.put("summary", "已加载技能指南: " + skill.getSlug());
        outcome.put("truncated", false);
        return ToolExecutionResult.ok(guide, outcome);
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
            outcome.put("status", "succeeded");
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
            ToolExecutionContext context, Map<String, Object> args) {
        SkillEntity skill = resolveVisibleSkill(context.ownerId(), args);
        if (skill == null) {
            return ToolExecutionResult.error("skill_not_found", "未找到可用的技能。");
        }
        String scriptPath = args.get("script_path") instanceof String s ? s : "";
        Map<String, Object> params =
                args.get("parameters") instanceof Map<?, ?> m
                        ? (Map<String, Object>) m
                        : Map.of();
        SkillVersionEntity version = skillService.getVersionEntity(skill.getCurrentVersionId());
        RunEntity run = context.runId() != null ? runMapper.selectById(context.runId()) : null;
        List<String> inputFiles =
                run != null && run.getInputFileIds() != null ? run.getInputFileIds() : List.of();
        try {
            ScriptExecutionOutcome execOutcome =
                    skillScriptExecutor.executeScript(
                            context.runId(),
                            context.sessionId(),
                            context.callId(),
                            skill,
                            version,
                            scriptPath,
                            params,
                            inputFiles);
            if (!execOutcome.success()) {
                return ToolExecutionResult.error(
                        execOutcome.errorCode(),
                        execOutcome.outputText().isBlank()
                                ? "技能脚本执行失败。"
                                : execOutcome.outputText());
            }
            Map<String, Object> outcome = new LinkedHashMap<>();
            outcome.put("status", "succeeded");
            outcome.put("execution_id", execOutcome.executionId());
            outcome.put("skill_id", skill.getId());
            outcome.put("script_path", scriptPath);
            outcome.put("summary", "技能脚本执行成功");
            outcome.put("truncated", false);
            return ToolExecutionResult.ok(execOutcome.outputText(), outcome);
        } catch (DomainException e) {
            return ToolExecutionResult.error(e.getCode(), "技能脚本执行失败。");
        }
    }

    private ToolExecutionResult executeSubagentDispatch(
            ToolExecutionContext context, Map<String, Object> args) {
        RunEntity parentRun =
                context.runId() != null ? runMapper.selectById(context.runId()) : null;
        if (parentRun == null) {
            parentRun = new RunEntity();
            parentRun.setId(context.runId());
            parentRun.setSessionId(context.sessionId());
            parentRun.setOwnerId(context.ownerId());
            parentRun.setDepth(0);
        }
        String subagentSlug = args.get("subagent_slug") instanceof String s ? s : "";
        String task = args.get("task") instanceof String s ? s : "";

        // 构造带真实 toolId 的候选工具清单，交由 SubagentDispatcher 按 allowed_tool_ids 过滤与拦截
        List<Map<String, Object>> parentTools = listToolsForRun(parentRun);
        Map<String, String> mcpModelToId = new LinkedHashMap<>();
        for (McpToolEntity mcpTool : listReadableEnabledMcpTools(parentRun.getOwnerId())) {
            mcpModelToId.put(mcpTool.getModelName(), mcpTool.getId());
        }
        List<SubagentToolCandidate> candidates = new ArrayList<>();
        for (Map<String, Object> t : parentTools) {
            Object fn = t.get("function");
            if (!(fn instanceof Map<?, ?> m)) {
                continue;
            }
            Object nObj = m.get("name");
            if (!(nObj instanceof String modelName)) {
                continue;
            }
            if (SubagentModels.DISPATCH_SUBAGENTS_MODEL_NAME.equals(modelName)) {
                continue;
            }
            String toolId = mapBuiltinToolId(modelName);
            if (toolId == null) {
                toolId = mcpModelToId.getOrDefault(modelName, modelName);
            }
            candidates.add(new SubagentToolCandidate(toolId, modelName, t));
        }

        return subagentDispatcher.dispatch(
                parentRun,
                subagentSlug,
                task,
                candidates,
                (run, toolName, argumentsJson) -> {
                    if (SubagentModels.DISPATCH_SUBAGENTS_MODEL_NAME.equals(toolName)
                            || SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID.equals(toolName)) {
                        return ToolExecutionResult.error(
                                "subagent_tool_forbidden", "子智能体禁止嵌套委派。");
                    }
                    return executeToolCall(
                            new ToolExecutionContext(
                                    run.getId(),
                                    run.getSessionId(),
                                    run.getOwnerId(),
                                    context.callId(),
                                    toolName,
                                    argumentsJson));
                });
    }

    private ToolExecutionResult executeMcpTool(
            String userId, String modelName, Map<String, Object> args) {
        McpToolEntity tool = findReadableEnabledMcpToolByModelName(userId, modelName);
        if (tool == null) {
            return ToolExecutionResult.error("tool_unavailable", "MCP 工具不可用或无权访问。");
        }
        McpServerEntity server = mcpServerMapper.selectById(tool.getServerId());
        if (server == null || !Boolean.TRUE.equals(server.getEnabled()) || server.getDeletedAt() != null) {
            return ToolExecutionResult.error("tool_unavailable", "MCP 服务已停用。");
        }

        try {
            McpServerConfig config =
                    McpModels.parseStoredConfig(server.getTransport(), server.getConfigJson());
            Map<String, String> secrets = mcpService.decryptServerSecrets(server);
            JsonNode resultNode =
                    mcpTransportClient.callTool(
                            config,
                            secrets,
                            tool.getRemoteName(),
                            args,
                            DEFAULT_MCP_TIMEOUT);

            String textOutput = extractMcpTextOutput(resultNode);
            Map<String, Object> outcomeData = new LinkedHashMap<>();
            outcomeData.put("status", "succeeded");
            outcomeData.put("text", textOutput);
            if (resultNode != null && resultNode.has("structuredContent")
                    && resultNode.get("structuredContent").isObject()) {
                outcomeData.put(
                        "structured",
                        JSON_MAPPER.convertValue(
                                resultNode.get("structuredContent"), new TypeReference<>() {}));
            }
            Map<String, String> resultLabels = toStringMap(tool.getResultLabelsJson());
            List<FormattedToolArgument> formattedResults =
                    approvalFormatter.projectWhitelistedResults(outcomeData, resultLabels);
            outcomeData.put("formatted_results", formattedResults);
            outcomeData.put(
                    "summary",
                    textOutput.length() > 300 ? textOutput.substring(0, 300) : textOutput);
            outcomeData.put("truncated", false);
            return ToolExecutionResult.ok(textOutput, outcomeData);
        } catch (DomainException e) {
            return ToolExecutionResult.error(e.getCode(), "MCP 工具调用失败。");
        } catch (Exception e) {
            return ToolExecutionResult.error("mcp_call_failed", "MCP 工具调用失败。");
        }
    }

    // =========================================================================
    // 辅助查询与转换
    // =========================================================================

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
                servers.stream()
                        .map(
                                s ->
                                        new ResourceAccessTarget(
                                                ResourceType.MCP_SERVER,
                                                s.getId(),
                                                VisibilityScope.fromValue(s.getVisibilityScope()),
                                                null,
                                                s.getOwnerDepartmentId()))
                        .toList();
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
                        .orderByAsc(McpToolEntity::getModelName));
    }

    private McpToolEntity findReadableEnabledMcpToolByModelName(String userId, String modelName) {
        return listReadableEnabledMcpTools(userId).stream()
                .filter(t -> Objects.equals(t.getModelName(), modelName))
                .findFirst()
                .orElse(null);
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

    private static String mapBuiltinToolId(String name) {
        return switch (name) {
            case BuiltinToolExecutor.SAVE_USER_MEMORY_TOOL_ID, "save_user_memory" ->
                    BuiltinToolExecutor.SAVE_USER_MEMORY_TOOL_ID;
            case BuiltinToolExecutor.SESSION_FILE_LIST_TOOL_ID,
                    "session_file_list",
                    "list_session_files" ->
                    BuiltinToolExecutor.SESSION_FILE_LIST_TOOL_ID;
            case BuiltinToolExecutor.SESSION_FILE_READ_TOOL_ID,
                    "session_file_read",
                    "read_session_file" ->
                    BuiltinToolExecutor.SESSION_FILE_READ_TOOL_ID;
            case BuiltinToolExecutor.KNOWLEDGE_SEARCH_TOOL_ID, "knowledge_search" ->
                    BuiltinToolExecutor.KNOWLEDGE_SEARCH_TOOL_ID;
            case SkillModels.SKILL_LOAD_TOOL_ID, "skill_load" -> SkillModels.SKILL_LOAD_TOOL_ID;
            case SkillModels.SKILL_READ_RESOURCE_TOOL_ID, "skill_read_resource" ->
                    SkillModels.SKILL_READ_RESOURCE_TOOL_ID;
            case SkillModels.SKILL_EXECUTE_TOOL_ID, "skill_execute" ->
                    SkillModels.SKILL_EXECUTE_TOOL_ID;
            case SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID, "dispatch_subagents" ->
                    SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID;
            default -> null;
        };
    }

    private static boolean isBuiltinCoreTool(String name) {
        return switch (name) {
            case BuiltinToolExecutor.SAVE_USER_MEMORY_TOOL_ID,
                    "save_user_memory",
                    BuiltinToolExecutor.SESSION_FILE_LIST_TOOL_ID,
                    "session_file_list",
                    "list_session_files",
                    BuiltinToolExecutor.SESSION_FILE_READ_TOOL_ID,
                    "session_file_read",
                    "read_session_file",
                    BuiltinToolExecutor.KNOWLEDGE_SEARCH_TOOL_ID,
                    "knowledge_search" ->
                    true;
            default -> false;
        };
    }

    private static boolean isAlwaysApprovalFreeBuiltin(String name) {
        return isBuiltinCoreTool(name)
                || "skill_load".equals(name)
                || SkillModels.SKILL_LOAD_TOOL_ID.equals(name)
                || "skill_read_resource".equals(name)
                || SkillModels.SKILL_READ_RESOURCE_TOOL_ID.equals(name)
                || "dispatch_subagents".equals(name)
                || SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID.equals(name);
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
            map.put("status", "succeeded");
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

    private static Map<String, Object> parseArguments(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed =
                    JSON_MAPPER.readValue(argumentsJson, new TypeReference<>() {});
            return parsed != null ? parsed : Map.of();
        } catch (Exception e) {
            return Map.of();
        }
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

    private static Map<String, String> toStringMap(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            if (entry.getValue() instanceof String s) {
                result.put(entry.getKey(), s);
            }
        }
        return result;
    }
}
