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
import com.athena.tool.model.ToolModels;
import com.athena.tool.model.ToolModels.ApprovalCardProjection;
import com.athena.tool.model.ToolModels.FormattedToolArgument;
import com.athena.tool.runtime.McpIdentityArgumentBinder;
import com.athena.tool.service.ToolApprovalFormatter;
import com.athena.web.DomainException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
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
        Map<String, String> parameterLabels = mcpTool != null && mcpTool.getParameterLabels() != null
                ? mcpTool.getParameterLabels()
                : Map.of();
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
        if (safeSandboxProjection == null) {
            return base;
        }
        return new ApprovalCardProjection(
                base.displayName(),
                base.approvalSummary(),
                base.formattedArguments(),
                base.hiddenArgumentCount(),
                safeSandboxProjection);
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
        if (mcpTool == null || outcome == null) {
            return List.of();
        }
        List<FormattedToolArgument> resultItems = toolApprovalFormatter.projectWhitelistedResults(
                outcome,
                mcpTool.getResultLabels() != null
                        ? mcpTool.getResultLabels()
                        : Map.of());
        return ToolModels.toFormattedArgumentMaps(resultItems);
    }

    /**
     * 为普通用户读时安全投影 MCP 工具执行结果：
     * - 成功态按 result_summary_template 渲染摘要（未配置或失败置空，绝不回退原始 text）；
     * - 按 result_labels 白名单输出 formatted_results 并统计 hidden_result_count；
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
            ToolApprovalFormatter.WhitelistedFieldsResult whitelisted = toolApprovalFormatter
                    .projectWhitelistedResultsWithHiddenCount(
                            rawOutcome,
                            mcpTool.getResultLabels() != null ? mcpTool.getResultLabels() : Map.of());
            projected.put("summary", renderedSummary);
            projected.put("formatted_results", ToolModels.toFormattedArgumentMaps(whitelisted.items()));
            projected.put("hidden_result_count", whitelisted.hiddenCount());
        } else {
            String fallbackSummary = rawOutcome.get("summary") instanceof String s ? s : "";
            projected.put("summary", fallbackSummary);
            projected.put("formatted_results", List.of());
            projected.put("hidden_result_count", 0);
        }
        projected.put("truncated", truncated);
        return projected;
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
