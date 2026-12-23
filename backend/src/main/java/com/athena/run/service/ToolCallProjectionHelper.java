package com.athena.run.service;

import com.athena.config.JacksonConfig;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.ToolKind;
import com.athena.sandbox.SandboxModels;
import com.athena.sandbox.SandboxModels.SafeSandboxApprovalProjection;
import com.athena.tool.model.ToolModels.ApprovalCardProjection;
import com.athena.tool.runtime.McpIdentityArgumentBinder;
import com.athena.tool.service.ToolApprovalFormatter;
import com.athena.web.DomainException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 通用工具调用审批卡片、参数提取及白名单结果投影组件，供主/子 Run 共用。
 */
@Component
public class ToolCallProjectionHelper {

    private final ExecutionMessageMapper executionMessageMapper;
    private final McpToolMapper mcpToolMapper;
    private final ToolApprovalFormatter toolApprovalFormatter;
    private final ObjectMapper objectMapper;
    private final McpIdentityArgumentBinder identityArgumentBinder;

    public ToolCallProjectionHelper(
            ExecutionMessageMapper executionMessageMapper,
            McpToolMapper mcpToolMapper,
            ToolApprovalFormatter toolApprovalFormatter,
            ObjectMapper objectMapper,
            McpIdentityArgumentBinder identityArgumentBinder) {
        this.executionMessageMapper = executionMessageMapper;
        this.mcpToolMapper = mcpToolMapper;
        this.toolApprovalFormatter = toolApprovalFormatter;
        this.objectMapper = objectMapper;
        this.identityArgumentBinder = identityArgumentBinder;
    }

    public McpToolEntity loadMcpToolMeta(RunToolCallEntity call) {
        if (call != null
                && call.getToolKind() == ToolKind.MCP
                && call.getToolId() != null) {
            return mcpToolMapper.selectById(call.getToolId());
        }
        return null;
    }

    /**
     * 批量加载 MCP 工具元数据，供子任务活跃工具安全展示名投影复用，避免 N+1 查询。
     */
    public Map<String, McpToolEntity> loadMcpToolMetaBatch(Collection<String> toolIds) {
        if (toolIds == null || toolIds.isEmpty()) {
            return Map.of();
        }
        List<McpToolEntity> rows = mcpToolMapper.selectBatchIds(toolIds);
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }
        Map<String, McpToolEntity> result = new LinkedHashMap<>(rows.size());
        for (McpToolEntity row : rows) {
            if (row != null && row.getId() != null) {
                result.put(row.getId(), row);
            }
        }
        return result;
    }

    /**
     * 轻量解析面向普通用户的安全工具展示名，绝不回退暴露底层 function_name（如 mcp__*）或内部 tool_id。
     */
    public String resolveSafeDisplayName(RunToolCallEntity call, McpToolEntity mcpTool) {
        if (call == null) {
            return null;
        }
        String metaDisplayName = mcpTool != null && mcpTool.getDisplayName() != null
                && !mcpTool.getDisplayName().isBlank()
                        ? mcpTool.getDisplayName().trim()
                        : null;
        String resolved = toolApprovalFormatter.resolveDisplayName(
                call.getToolId(),
                call.getToolKind() != null ? call.getToolKind().value() : null,
                call.getFunctionName(),
                metaDisplayName);
        if (resolved != null && !resolved.isBlank()) {
            return resolved.trim();
        }
        return call.getToolKind() == ToolKind.MCP ? "外部工具" : null;
    }

    private static final Map<String, String> SANDBOX_PARAMETER_LABELS = buildSandboxLabels();

    private static Map<String, String> buildSandboxLabels() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("runtime", "运行环境");
        labels.put("purpose", "执行目的");
        labels.put("input_file_ids", "输入文件");
        labels.put("timeout_seconds", "超时(秒)");
        return Collections.unmodifiableMap(labels);
    }

    public ApprovalCardProjection buildToolCardProjection(
            RunToolCallEntity call, McpToolEntity mcpTool) {
        return buildToolCardProjection(null, call, mcpTool);
    }

    public ApprovalCardProjection buildToolCardProjection(
            RunEntity run, RunToolCallEntity call, McpToolEntity mcpTool) {
        Map<String, Object> arguments = extractCallArguments(call);
        String metaDisplayName = mcpTool != null ? mcpTool.getDisplayName() : null;
        String summaryTemplate = mcpTool != null ? mcpTool.getApprovalSummaryTemplate() : null;
        Map<String, String> parameterLabels = Map.of();
        Map<String, Object> formattedSourceArgs = arguments;
        if (mcpTool != null && run != null) {
            formattedSourceArgs = identityArgumentBinder.applyForDisplay(
                    run.getOwnerId(), mcpTool.getInputSchema(), formattedSourceArgs);
        }
        Map<String, Object> safeSandboxProjection = null;
        if (mcpTool == null && isSandboxExecuteCall(call)) {
            boolean hasPurpose = arguments.get("purpose") instanceof String p && !p.isBlank();
            summaryTemplate = hasPurpose
                    ? "在隔离沙盒中运行 [(${fmt(args['runtime'])})] 脚本：[(${fmt(args['purpose'])})]"
                    : "在隔离沙盒中运行 [(${fmt(args['runtime'])})] 脚本";
            parameterLabels = SANDBOX_PARAMETER_LABELS;
            Map<String, Object> withoutScript = new LinkedHashMap<>(arguments);
            withoutScript.remove("script");
            formattedSourceArgs = withoutScript;
            safeSandboxProjection = buildSafeSandboxProjection(run, arguments).toMap();
        }
        ApprovalCardProjection base = toolApprovalFormatter.formatApprovalCard(
                call.getToolId(),
                call.getToolKind() != null ? call.getToolKind().value() : null,
                call.getFunctionName(),
                metaDisplayName,
                summaryTemplate,
                parameterLabels,
                formattedSourceArgs);
        if (safeSandboxProjection != null) {
            return new ApprovalCardProjection(
                    base.displayName(),
                    base.approvalSummary(),
                    base.formattedArguments(),
                    base.hiddenArgumentCount(),
                    safeSandboxProjection);
        }
        return applyBuiltinSummaryFallback(call, mcpTool, arguments, base);
    }

    private static ApprovalCardProjection applyBuiltinSummaryFallback(
            RunToolCallEntity call,
            McpToolEntity mcpTool,
            Map<String, Object> arguments,
            ApprovalCardProjection base) {
        if (mcpTool != null || (base.approvalSummary() != null && !base.approvalSummary().isBlank())) {
            return base;
        }
        String builtinSummary = buildBuiltinParameterSummary(call.getFunctionName(), arguments);
        if (builtinSummary == null) {
            return base;
        }
        return new ApprovalCardProjection(
                base.displayName(),
                builtinSummary,
                base.formattedArguments(),
                base.hiddenArgumentCount(),
                null);
    }

    /**
     * 计算沙盒即时脚本调用的预期审批 SHA-256（参数或脚本无效时返回 null）。
     */
    public String computeExpectedSandboxApprovalHash(RunEntity run, RunToolCallEntity call) {
        if (!isSandboxExecuteCall(call)) {
            return null;
        }
        SafeSandboxApprovalProjection projection = buildSafeSandboxProjection(run, extractCallArguments(call));
        return projection.canApprove() ? projection.scriptSha256() : null;
    }

    private static SafeSandboxApprovalProjection buildSafeSandboxProjection(
            RunEntity run, Map<String, Object> arguments) {
        Map<String, Object> safeArgs = arguments != null ? arguments : Map.of();
        String rawRuntime = safeArgs.get("runtime") instanceof String s && !s.isBlank() ? s : "python";
        String normalizedRuntime = "python";
        boolean validRuntime = true;
        try {
            normalizedRuntime = SandboxModels.normalizeRuntime(rawRuntime);
        } catch (DomainException e) {
            validRuntime = false;
            normalizedRuntime = rawRuntime.trim();
        }

        String purpose = safeArgs.get("purpose") instanceof String p && !p.isBlank() ? p.trim() : null;
        String script = safeArgs.get("script") instanceof String s ? s : "";
        boolean validScript = !script.isBlank()
                && script.length() <= SandboxModels.MAX_INLINE_SCRIPT_CHARS
                && script.indexOf('\0') < 0;
        List<String> mergedInputIds = SandboxModels.mergeInputFileIds(
                run != null ? run.getInputFileIds() : null,
                safeArgs.get("input_file_ids"));
        Integer explicitTimeout = SandboxModels.extractExplicitTimeoutSeconds(safeArgs.get("timeout_seconds"));
        boolean canApprove = validRuntime && validScript;
        String sha256 = canApprove
                ? SandboxModels.computeSandboxApprovalHash(
                        normalizedRuntime, script, mergedInputIds, explicitTimeout)
                : "";
        return new SafeSandboxApprovalProjection(
                canApprove,
                normalizedRuntime,
                purpose,
                script,
                sha256,
                SandboxModels.countScriptLines(script),
                script.length(),
                mergedInputIds,
                explicitTimeout);
    }

    public static boolean isSandboxExecuteCall(RunToolCallEntity call) {
        if (call == null) {
            return false;
        }
        return SandboxModels.isSandboxExecuteCall(call.getToolId(), call.getFunctionName());
    }

    public List<Map<String, Object>> projectWhitelistedResults(
            Map<String, Object> outcome, McpToolEntity mcpTool) {
        return List.of();
    }

    /**
     * 为普通用户读时安全投影 MCP 工具执行结果：
     * - 成功态按 result_summary_template 渲染摘要（未配置或失败置空，绝不回退原始 text）；
     * - 非成功态提取可读错误文案（绝不透出原始 JSON）；
     * - 仅输出安全字段，绝不透出原始 text 与 structured。
     */
    public Map<String, Object> projectMcpOutcome(
            Map<String, Object> rawOutcome, McpToolEntity mcpTool) {
        if (rawOutcome == null || mcpTool == null) {
            return rawOutcome;
        }
        String status = rawOutcome.get("status") != null
                ? String.valueOf(rawOutcome.get("status"))
                : "unknown";
        boolean truncated = Boolean.TRUE.equals(rawOutcome.get("truncated"));

        Map<String, Object> projected = new LinkedHashMap<>();
        projected.put("status", status);
        if ("ok".equals(status)) {
            Map<String, Object> resultMapping = toolApprovalFormatter.extractResultMapping(rawOutcome);
            String renderedSummary = "";
            String template = mcpTool.getResultSummaryTemplate();
            if (template != null && !template.isBlank() && !resultMapping.isEmpty()) {
                String rendered = toolApprovalFormatter.renderResultSummary(
                        template, resultMapping, mcpTool.getId());
                if (rendered != null && !rendered.isBlank()) {
                    renderedSummary = rendered;
                }
            }
            projected.put("summary", renderedSummary);
            projected.put("formatted_results", List.of());
            projected.put("hidden_result_count", 0);
        } else {
            String fallbackSummary = rawOutcome.get("summary") instanceof String s ? s : "";
            projected.put("summary", extractReadableErrorText(fallbackSummary));
            projected.put("formatted_results", List.of());
            projected.put("hidden_result_count", 0);
        }
        projected.put("truncated", truncated);
        return projected;
    }

    private String extractReadableErrorText(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("{")) {
            try {
                var node = objectMapper.readTree(trimmed);
                if (node != null && node.isObject()) {
                    for (String field : List.of("message", "error", "detail")) {
                        var candidate = node.get(field);
                        if (candidate != null && candidate.isTextual() && !candidate.asText().isBlank()) {
                            return candidate.asText().trim();
                        }
                    }
                }
            } catch (Exception ignored) {
                return trimmed;
            }
        }
        return trimmed;
    }

    private static String buildBuiltinParameterSummary(String functionName, Map<String, Object> args) {
        if (functionName == null || args == null || args.isEmpty()) {
            return null;
        }
        return switch (functionName) {
            case "knowledge_search" -> optionalText(args, "query")
                    .map(q -> "检索企业知识库：" + q)
                    .orElse(null);
            case "memory_search" -> optionalText(args, "query")
                    .map(q -> "检索长期记忆：" + q)
                    .orElse(null);
            case "memory_save" -> optionalText(args, "content")
                    .map(c -> "保存长期记忆：" + c)
                    .orElse(null);
            case "memory_update" -> optionalText(args, "content")
                    .map(c -> "更新长期记忆：" + c)
                    .orElse(null);
            case "memory_delete" -> optionalText(args, "reason")
                    .map(r -> "删除长期记忆，原因：" + r)
                    .orElse("删除指定长期记忆");
            case "read_session_file" -> optionalText(args, "query")
                    .map(q -> "检索会话文件内容：" + q)
                    .orElse("读取会话附件内容");
            case "search_session_history" -> optionalText(args, "query")
                    .map(q -> "检索会话历史：" + q)
                    .orElse("列出当前会话最近工具调用");
            case "get_tool_call_result" -> optionalText(args, "query")
                    .map(q -> "读取工具历史结果，关键词：" + q)
                    .orElse("读取指定历史工具调用结果");
            case "dispatch_subagents" -> summarizeSubagentTasks(args.get("tasks"));
            default -> null;
        };
    }

    private static java.util.Optional<String> optionalText(Map<String, Object> args, String key) {
        Object val = args.get(key);
        if (val instanceof String s && !s.isBlank()) {
            String trimmed = s.trim();
            return java.util.Optional.of(trimmed.length() > 160 ? trimmed.substring(0, 159) + "…" : trimmed);
        }
        return java.util.Optional.empty();
    }

    private static String summarizeSubagentTasks(Object rawTasks) {
        if (!(rawTasks instanceof List<?> list) || list.isEmpty()) {
            return null;
        }
        List<String> lines = new java.util.ArrayList<>();
        for (int i = 0; i < Math.min(list.size(), 5); i++) {
            Object item = list.get(i);
            if (item instanceof Map<?, ?> map && map.get("task") instanceof String task && !task.isBlank()) {
                String clean = task.trim().replaceAll("\\s+", " ");
                if (clean.length() > 120) {
                    clean = clean.substring(0, 119) + "…";
                }
                lines.add((i + 1) + ". " + clean);
            }
        }
        return lines.isEmpty() ? "委派 " + list.size() + " 项协作任务" : String.join("\n", lines);
    }

    public Map<String, Object> extractCallArguments(RunToolCallEntity call) {
        return parseArgumentsJson(objectMapper, extractCallArgumentsJson(executionMessageMapper, call));
    }

    public static String extractCallArgumentsJson(
            ExecutionMessageMapper executionMessageMapper, RunToolCallEntity call) {
        if (call == null
                || call.getCallMessageId() == null
                || call.getProtocolToolCallId() == null) {
            return null;
        }
        ExecutionMessageEntity msg = executionMessageMapper.selectById(call.getCallMessageId());
        if (msg == null || msg.getParts() == null) {
            return null;
        }
        return MessageModels.findToolCallArgumentsJson(msg.getParts(), call.getProtocolToolCallId());
    }

    public static Map<String, Object> parseArgumentsJson(String json) {
        return parseArgumentsJson(JacksonConfig.sharedJsonMapper(), json);
    }

    private static Map<String, Object> parseArgumentsJson(ObjectMapper mapper, String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = mapper.readValue(json, new TypeReference<>() {
            });
            return parsed != null ? parsed : Map.of();
        } catch (Exception ignored) {
            return Map.of();
        }
    }
}
