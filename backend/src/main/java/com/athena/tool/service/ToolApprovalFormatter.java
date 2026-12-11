package com.athena.tool.service;

import com.athena.config.JacksonConfig;
import com.athena.tool.model.ToolModels.ApprovalCardProjection;
import com.athena.tool.model.ToolModels.FormattedToolArgument;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 工具业务化审批卡片与安全结果投影格式化器。
 */
@Component
public class ToolApprovalFormatter {

    public static final int MAX_FORMATTED_ARGUMENT_VALUE_CHARS = 500;
    public static final int MAX_APPROVAL_SUMMARY_RENDERED_CHARS = 1000;

    private static final Pattern SUMMARY_PLACEHOLDER_PATTERN = Pattern.compile("\\{([^{}]+)\\}");
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private static final Map<String, String> BUILTIN_DISPLAY_NAMES =
            Map.ofEntries(
                    Map.entry("builtin_knowledge_search", "查阅企业知识库"),
                    Map.entry("knowledge_search", "查阅企业知识库"),
                    Map.entry("builtin_session_file_list", "查看会话文件"),
                    Map.entry("list_session_files", "查看会话文件"),
                    Map.entry("builtin_session_file_read", "读取会话文件"),
                    Map.entry("read_session_file", "读取会话文件"),
                    Map.entry("builtin_save_user_memory", "记录长期记忆"),
                    Map.entry("save_user_memory", "记录长期记忆"),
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

    /**
     * 组装面向业务人员的中文待审批卡片投影。
     */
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

        String approvalSummary = renderApprovalSummary(approvalSummaryTemplate, safeArgs);
        WhitelistedFieldsResult projected = projectWhitelistedFields(safeArgs, safeLabels);
        return new ApprovalCardProjection(
                displayName,
                approvalSummary,
                projected.items(),
                projected.hiddenCount());
    }

    /**
     * 统一解析面向普通用户展示的工具业务名称。
     */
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

    /**
     * 使用纯正则 {key} 字典查表安全渲染审批摘要，严禁使用 String.format 防止格式化注入。
     */
    public String renderApprovalSummary(String template, Map<String, Object> arguments) {
        if (template == null || template.isBlank()) {
            return null;
        }
        String cleaned = sanitizeDisplayText(template).trim();
        if (cleaned.isEmpty()) {
            return null;
        }
        Map<String, Object> safeArgs = arguments != null ? arguments : Map.of();
        Matcher matcher = SUMMARY_PLACEHOLDER_PATTERN.matcher(cleaned);
        StringBuilder sb = new StringBuilder(cleaned.length());
        while (matcher.find()) {
            String key = matcher.group(1);
            String replacement =
                    safeArgs.containsKey(key)
                            ? formatArgumentValue(safeArgs.get(key))
                            : matcher.group(0);
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        return truncateText(sb.toString(), MAX_APPROVAL_SUMMARY_RENDERED_CHARS);
    }

    public record WhitelistedFieldsResult(
            List<FormattedToolArgument> items, int hiddenCount) {}

    /**
     * 按白名单标签映射严格投影可读字段，未映射字段仅计入隐藏计数绝不透出原键名。
     */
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

    /**
     * 按管理员配置的 result_labels 白名单精确抽取 MCP 结果字段，绝不透出未命中字段或原始文本。
     */
    public List<FormattedToolArgument> projectWhitelistedResults(
            Map<String, Object> outcomeData, Map<String, String> resultLabels) {
        if (resultLabels == null
                || resultLabels.isEmpty()
                || outcomeData == null
                || outcomeData.isEmpty()) {
            return List.of();
        }
        Map<String, Object> targetMapping = null;
        Object structured = outcomeData.get("structured");
        if (structured instanceof Map<?, ?> rawMap) {
            targetMapping = toStringObjectMap(rawMap);
        } else if (outcomeData.get("text") instanceof String rawText && !rawText.isBlank()) {
            try {
                Map<String, Object> parsed =
                        JSON_MAPPER.readValue(rawText, new TypeReference<>() {});
                if (parsed != null) {
                    targetMapping = parsed;
                }
            } catch (Exception ignored) {
                targetMapping = null;
            }
        }
        if (targetMapping == null || targetMapping.isEmpty()) {
            return List.of();
        }
        return projectWhitelistedFields(targetMapping, resultLabels).items();
    }

    /**
     * 将工具原始 JSON 参数值格式化为面向业务用户的安全可读文本。
     */
    public String formatArgumentValue(Object value) {
        if (value == null) {
            return "无";
        }
        if (value instanceof Boolean b) {
            return b ? "是" : "否";
        }
        if (value instanceof Number) {
            return String.valueOf(value);
        }
        if (value instanceof String s) {
            return truncateText(sanitizeDisplayText(s), MAX_FORMATTED_ARGUMENT_VALUE_CHARS);
        }
        if (value instanceof List<?> list) {
            if (list.isEmpty()) {
                return "无";
            }
            boolean allScalar = true;
            for (Object item : list) {
                if (item != null
                        && !(item instanceof Boolean)
                        && !(item instanceof Number)
                        && !(item instanceof String)) {
                    allScalar = false;
                    break;
                }
            }
            if (allScalar) {
                List<String> rendered = new ArrayList<>(list.size());
                for (Object item : list) {
                    rendered.add(formatArgumentValue(item));
                }
                return truncateText(
                        String.join("、", rendered), MAX_FORMATTED_ARGUMENT_VALUE_CHARS);
            }
            try {
                String compact = JSON_MAPPER.writeValueAsString(list);
                return truncateText(
                        sanitizeDisplayText(compact), MAX_FORMATTED_ARGUMENT_VALUE_CHARS);
            } catch (Exception e) {
                return truncateText(
                        sanitizeDisplayText(String.valueOf(list)),
                        MAX_FORMATTED_ARGUMENT_VALUE_CHARS);
            }
        }
        if (value instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                return "无";
            }
            try {
                String compact = JSON_MAPPER.writeValueAsString(map);
                return truncateText(
                        sanitizeDisplayText(compact), MAX_FORMATTED_ARGUMENT_VALUE_CHARS);
            } catch (Exception e) {
                return truncateText(
                        sanitizeDisplayText(String.valueOf(map)),
                        MAX_FORMATTED_ARGUMENT_VALUE_CHARS);
            }
        }
        return truncateText(
                sanitizeDisplayText(String.valueOf(value)), MAX_FORMATTED_ARGUMENT_VALUE_CHARS);
    }

    private static String sanitizeDisplayText(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.getType(ch) != Character.CONTROL || ch == '\n' || ch == '\t') {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static String truncateText(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength - 1) + "…";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toStringObjectMap(Map<?, ?> raw) {
        return (Map<String, Object>) raw;
    }
}
