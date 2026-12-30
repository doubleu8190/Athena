package com.athena.tool.service;

import com.athena.config.JacksonConfig;
import com.athena.tool.model.ToolModels.ApprovalCardProjection;
import com.athena.tool.model.ToolModels.FormattedToolArgument;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 工具业务化审批卡片与安全结果投影格式化器。 */
@Component
public class ToolApprovalFormatter {

    public static final int MAX_FORMATTED_ARGUMENT_VALUE_CHARS =
            ApprovalSummaryText.MAX_VALUE_CHARS;
    public static final int MAX_APPROVAL_SUMMARY_RENDERED_CHARS = 1000;

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private final ApprovalSummaryRenderer summaryRenderer = new ApprovalSummaryRenderer();

    private static final Map<String, String> BUILTIN_DISPLAY_NAMES =
            Map.ofEntries(
                    Map.entry("builtin_knowledge_search", "查阅企业知识库"),
                    Map.entry("knowledge_search", "查阅企业知识库"),
                    Map.entry("builtin_session_file_list", "查看会话文件"),
                    Map.entry("list_session_files", "查看会话文件"),
                    Map.entry("builtin_session_file_read", "读取会话文件"),
                    Map.entry("read_session_file", "读取会话文件"),
                    Map.entry("builtin_memory_save", "记录长期记忆"),
                    Map.entry("memory_save", "记录长期记忆"),
                    Map.entry("builtin_memory_search", "检索长期记忆"),
                    Map.entry("memory_search", "检索长期记忆"),
                    Map.entry("builtin_memory_update", "更新长期记忆"),
                    Map.entry("memory_update", "更新长期记忆"),
                    Map.entry("builtin_memory_delete", "删除长期记忆"),
                    Map.entry("memory_delete", "删除长期记忆"),
                    Map.entry("builtin_session_history_search", "检索会话历史记录"),
                    Map.entry("search_session_history", "检索会话历史记录"),
                    Map.entry("builtin_tool_call_result_get", "读取工具调用原值"),
                    Map.entry("get_tool_call_result", "读取工具调用原值"),
                    Map.entry("builtin_dispatch_subagents", "协调协作助手"),
                    Map.entry("dispatch_subagents", "协调协作助手"),
                    Map.entry("builtin_request_user_input", "请求补充信息"),
                    Map.entry("request_user_input", "请求补充信息"),
                    Map.entry("builtin_skill_load", "加载技能指南"),
                    Map.entry("skill_load", "加载技能指南"),
                    Map.entry("builtin_skill_read_resource", "读取技能资源"),
                    Map.entry("skill_read_resource", "读取技能资源"),
                    Map.entry("builtin_skill_execute", "执行技能脚本"),
                    Map.entry("skill_execute", "执行技能脚本"),
                    Map.entry("builtin_sandbox_execute", "沙盒执行脚本"),
                    Map.entry("sandbox_execute", "沙盒执行脚本"));

    /** 组装面向业务人员的中文待审批卡片投影。 */
    public ApprovalCardProjection formatApprovalCard(
            String toolId,
            String toolKind,
            String functionName,
            String metaDisplayName,
            String approvalSummaryTemplate,
            Map<String, String> parameterLabels,
            Map<String, Object> arguments) {
        String displayName = resolveDisplayName(toolId, toolKind, functionName, metaDisplayName);
        Map<String, Object> safeArgs = arguments != null ? arguments : Map.of();
        Map<String, String> safeLabels = parameterLabels != null ? parameterLabels : Map.of();

        String approvalSummary = summaryRenderer.render(approvalSummaryTemplate, safeArgs, toolId);
        WhitelistedFieldsResult projected = projectWhitelistedFields(safeArgs, safeLabels);
        return new ApprovalCardProjection(
                displayName, approvalSummary, projected.items(), projected.hiddenCount(), null);
    }

    /** 统一解析面向普通用户展示的工具业务名称。 */
    public String resolveDisplayName(
            String toolId, String toolKind, String functionName, String metaDisplayName) {
        if (!"mcp".equalsIgnoreCase(toolKind)) {
            if (toolId != null && BUILTIN_DISPLAY_NAMES.containsKey(toolId)) {
                return BUILTIN_DISPLAY_NAMES.get(toolId);
            }
            if (functionName != null && BUILTIN_DISPLAY_NAMES.containsKey(functionName)) {
                return BUILTIN_DISPLAY_NAMES.get(functionName);
            }
        }
        return metaDisplayName;
    }

    /** 使用受限 Thymeleaf 文本方言渲染审批摘要。 */
    public String renderApprovalSummary(String template, Map<String, Object> arguments) {
        return summaryRenderer.render(template, arguments);
    }

    public record WhitelistedFieldsResult(List<FormattedToolArgument> items, int hiddenCount) {}

    /** 按白名单标签映射严格投影可读字段，未映射字段仅计入隐藏计数绝不透出原键名。 */
    public WhitelistedFieldsResult projectWhitelistedFields(
            Map<String, Object> payload, Map<String, String> labels) {
        if (payload == null || payload.isEmpty()) {
            return new WhitelistedFieldsResult(List.of(), 0);
        }
        Map<String, String> safeLabels = labels != null ? labels : Map.of();
        List<FormattedToolArgument> items = new ArrayList<>();
        for (Map.Entry<String, String> entry : safeLabels.entrySet()) {
            String key = entry.getKey();
            if (payload.containsKey(key)) {
                items.add(
                        new FormattedToolArgument(
                                key, entry.getValue(), formatArgumentValue(payload.get(key))));
            }
        }
        int hiddenCount = 0;
        for (String key : payload.keySet()) {
            if (!safeLabels.containsKey(key)) {
                hiddenCount++;
            }
        }
        return new WhitelistedFieldsResult(List.copyOf(items), hiddenCount);
    }

    /** 使用受限 Thymeleaf 文本方言渲染结果摘要（根变量为 result）。 */
    public String renderResultSummary(
            String template, Map<String, Object> resultData, String source) {
        return summaryRenderer.renderResult(template, resultData, source);
    }

    /** 按管理员配置的 result_labels 白名单精确抽取 MCP 结果字段，并统计隐藏字段数。 */
    public WhitelistedFieldsResult projectWhitelistedResultsWithHiddenCount(
            Map<String, Object> outcomeData, Map<String, String> resultLabels) {
        Map<String, Object> targetMapping = extractResultMapping(outcomeData);
        if (targetMapping.isEmpty()) {
            return new WhitelistedFieldsResult(List.of(), 0);
        }
        return projectWhitelistedFields(targetMapping, resultLabels);
    }

    /** 按管理员配置的 result_labels 白名单精确抽取 MCP 结果字段，绝不透出未命中字段或原始文本。 */
    public List<FormattedToolArgument> projectWhitelistedResults(
            Map<String, Object> outcomeData, Map<String, String> resultLabels) {
        if (resultLabels == null || resultLabels.isEmpty()) {
            return List.of();
        }
        return projectWhitelistedResultsWithHiddenCount(outcomeData, resultLabels).items();
    }

    public Map<String, Object> extractResultMapping(Map<String, Object> outcomeData) {
        if (outcomeData == null || outcomeData.isEmpty()) {
            return Map.of();
        }
        Object structured = outcomeData.get("structured");
        if (structured instanceof Map<?, ?> rawMap && !rawMap.isEmpty()) {
            return toStringObjectMap(rawMap);
        }
        if (outcomeData.get("text") instanceof String rawText && !rawText.isBlank()) {
            try {
                Map<String, Object> parsed =
                        JSON_MAPPER.readValue(rawText, new TypeReference<>() {});
                if (parsed != null && !parsed.isEmpty()) {
                    return parsed;
                }
            } catch (Exception ignored) {
                return Map.of();
            }
        }
        return Map.of();
    }

    /** 将工具原始 JSON 参数值格式化为面向业务用户的安全可读文本。 */
    public String formatArgumentValue(Object value) {
        return ApprovalSummaryText.format(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toStringObjectMap(Map<?, ?> raw) {
        return (Map<String, Object>) raw;
    }
}
