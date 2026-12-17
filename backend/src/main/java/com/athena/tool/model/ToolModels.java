package com.athena.tool.model;

import com.athena.common.CommonUtils;
import com.athena.common.StrictJsonNodes;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;

/**
 * 工具目录 DTO、审批展示元信息校验与投影模型。
 */
public final class ToolModels {

    private ToolModels() {
    }

    public static final int MAX_TOOL_DISPLAY_NAME_LENGTH = 120;
    public static final int MAX_APPROVAL_SUMMARY_TEMPLATE_LENGTH = 500;
    public static final int MAX_RESULT_SUMMARY_TEMPLATE_LENGTH = 500;
    public static final int MAX_PARAMETER_LABELS_COUNT = 50;
    public static final int MAX_PARAMETER_LABEL_KEY_LENGTH = 128;
    public static final int MAX_PARAMETER_LABEL_VALUE_LENGTH = 120;

    public static final ToolSideEffectLevel SIDE_EFFECT_READ_ONLY = ToolSideEffectLevel.READ_ONLY;

    public record AdminToolResponse(
            String toolId,
            String functionName,
            String description,
            Map<String, Object> inputSchema,
            Map<String, Object> outputSchema,
            String serverId,
            String remoteName,
            boolean requiresApproval,
            boolean boundToMainAgent,
            ToolSideEffectLevel sideEffectLevel,
            String displayName,
            String approvalSummaryTemplate,
            String resultSummaryTemplate,
            Map<String, String> parameterLabels,
            Map<String, String> resultLabels) {
    }

    public record AdminToolListResponse(
            List<AdminToolResponse> items, long total, int page, int pageSize) {
    }

    public record ToolBatchApprovalRequest(List<String> toolIds, Boolean requiresApproval) {
    }

    public record AdminToolBatchApprovalResponse(
            int updatedCount, List<AdminToolResponse> items) {
    }

    public record ToolBatchMainAgentBindingRequest(List<String> toolIds, Boolean boundToMainAgent) {
    }

    public record AdminToolBatchMainAgentBindingResponse(
            int updatedCount, List<AdminToolResponse> items) {
    }

    public record ToolSummaryTemplateGenerateResponse(String template) {
    }

    public record FormattedToolArgument(String key, String label, String value) {
    }

    public record ApprovalCardProjection(
            String displayName,
            String approvalSummary,
            List<FormattedToolArgument> formattedArguments,
            int hiddenArgumentCount,
            Map<String, Object> safeSandboxProjection) {

        public ApprovalCardProjection(
                String displayName,
                String approvalSummary,
                List<FormattedToolArgument> formattedArguments,
                int hiddenArgumentCount) {
            this(displayName, approvalSummary, formattedArguments, hiddenArgumentCount, null);
        }
    }

    /**
     * 管理员局部更新工具审批与业务展示元信息补丁（使用 *Set 区分未传与显式传 null）。
     */
    public record ToolMetadataPatch(
            boolean requiresApprovalSet,
            Boolean requiresApproval,
            boolean boundToMainAgentSet,
            Boolean boundToMainAgent,
            boolean sideEffectLevelSet,
            ToolSideEffectLevel sideEffectLevel,
            boolean displayNameSet,
            String displayName,
            boolean approvalSummaryTemplateSet,
            String approvalSummaryTemplate,
            boolean resultSummaryTemplateSet,
            String resultSummaryTemplate,
            boolean parameterLabelsSet,
            Map<String, String> parameterLabels,
            boolean resultLabelsSet,
            Map<String, String> resultLabels) {

        public ToolMetadataPatch(
                boolean requiresApprovalSet,
                Boolean requiresApproval,
                boolean sideEffectLevelSet,
                ToolSideEffectLevel sideEffectLevel,
                boolean displayNameSet,
                String displayName,
                boolean approvalSummaryTemplateSet,
                String approvalSummaryTemplate,
                boolean resultSummaryTemplateSet,
                String resultSummaryTemplate,
                boolean parameterLabelsSet,
                Map<String, String> parameterLabels,
                boolean resultLabelsSet,
                Map<String, String> resultLabels) {
            this(
                    requiresApprovalSet,
                    requiresApproval,
                    false,
                    null,
                    sideEffectLevelSet,
                    sideEffectLevel,
                    displayNameSet,
                    displayName,
                    approvalSummaryTemplateSet,
                    approvalSummaryTemplate,
                    resultSummaryTemplateSet,
                    resultSummaryTemplate,
                    parameterLabelsSet,
                    parameterLabels,
                    resultLabelsSet,
                    resultLabels);
        }

        public ToolMetadataPatch(
                boolean requiresApprovalSet,
                Boolean requiresApproval,
                boolean sideEffectLevelSet,
                ToolSideEffectLevel sideEffectLevel,
                boolean displayNameSet,
                String displayName,
                boolean approvalSummaryTemplateSet,
                String approvalSummaryTemplate,
                boolean parameterLabelsSet,
                Map<String, String> parameterLabels,
                boolean resultLabelsSet,
                Map<String, String> resultLabels) {
            this(
                    requiresApprovalSet,
                    requiresApproval,
                    false,
                    null,
                    sideEffectLevelSet,
                    sideEffectLevel,
                    displayNameSet,
                    displayName,
                    approvalSummaryTemplateSet,
                    approvalSummaryTemplate,
                    false,
                    null,
                    parameterLabelsSet,
                    parameterLabels,
                    resultLabelsSet,
                    resultLabels);
        }

        public ToolMetadataPatch(
                boolean requiresApprovalSet,
                Boolean requiresApproval,
                boolean displayNameSet,
                String displayName,
                boolean approvalSummaryTemplateSet,
                String approvalSummaryTemplate,
                boolean parameterLabelsSet,
                Map<String, String> parameterLabels,
                boolean resultLabelsSet,
                Map<String, String> resultLabels) {
            this(
                    requiresApprovalSet,
                    requiresApproval,
                    false,
                    null,
                    false,
                    null,
                    displayNameSet,
                    displayName,
                    approvalSummaryTemplateSet,
                    approvalSummaryTemplate,
                    false,
                    null,
                    parameterLabelsSet,
                    parameterLabels,
                    resultLabelsSet,
                    resultLabels);
        }

        private static final Set<String> ALLOWED_FIELDS = Set.of(
                "requires_approval",
                "bound_to_main_agent",
                "side_effect_level",
                "display_name",
                "approval_summary_template",
                "result_summary_template",
                "parameter_labels",
                "result_labels");

        public static ToolMetadataPatch fromJsonNode(JsonNode body) {
            StrictJsonNodes.validateAllowedFields(body, ALLOWED_FIELDS, "mcp_request_invalid");
            if (body.isEmpty()) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
            }

            boolean requiresApprovalSet = body.has("requires_approval");
            Boolean requiresApproval = requiresApprovalSet
                    ? StrictJsonNodes.requireBoolean(body.get("requires_approval"), "mcp_request_invalid")
                    : null;

            boolean boundToMainAgentSet = body.has("bound_to_main_agent");
            Boolean boundToMainAgent = boundToMainAgentSet
                    ? StrictJsonNodes.requireBoolean(body.get("bound_to_main_agent"), "mcp_request_invalid")
                    : null;

            boolean sideEffectLevelSet = body.has("side_effect_level");
            ToolSideEffectLevel sideEffectLevel = sideEffectLevelSet
                    ? parseSideEffectLevel(body.get("side_effect_level"))
                    : null;

            boolean displayNameSet = body.has("display_name");
            String displayName = displayNameSet
                    ? StrictJsonNodes.optionalText(body.get("display_name"), "mcp_request_invalid")
                    : null;

            boolean templateSet = body.has("approval_summary_template");
            String template = templateSet
                    ? StrictJsonNodes.optionalText(body.get("approval_summary_template"), "mcp_request_invalid")
                    : null;

            boolean resultTemplateSet = body.has("result_summary_template");
            String resultTemplate = resultTemplateSet
                    ? StrictJsonNodes.optionalText(body.get("result_summary_template"), "mcp_request_invalid")
                    : null;

            boolean paramLabelsSet = body.has("parameter_labels");
            Map<String, String> paramLabels = paramLabelsSet
                    ? StrictJsonNodes.optionalStringMap(body.get("parameter_labels"), "mcp_request_invalid")
                    : null;

            boolean resultLabelsSet = body.has("result_labels");
            Map<String, String> resultLabels = resultLabelsSet
                    ? StrictJsonNodes.optionalStringMap(body.get("result_labels"), "mcp_request_invalid")
                    : null;

            return new ToolMetadataPatch(
                    requiresApprovalSet,
                    requiresApproval,
                    boundToMainAgentSet,
                    boundToMainAgent,
                    sideEffectLevelSet,
                    sideEffectLevel,
                    displayNameSet,
                    displayName,
                    templateSet,
                    template,
                    resultTemplateSet,
                    resultTemplate,
                    paramLabelsSet,
                    paramLabels,
                    resultLabelsSet,
                    resultLabels);
        }

        private static ToolSideEffectLevel parseSideEffectLevel(JsonNode node) {
            String raw = StrictJsonNodes.requireText(node, "mcp_request_invalid");
            if (raw.isBlank()) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
            }
            try {
                return ToolSideEffectLevel.fromValue(raw);
            } catch (IllegalArgumentException e) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_metadata_invalid");
            }
        }

        public boolean hasUpdates() {
            return requiresApprovalSet
                    || boundToMainAgentSet
                    || sideEffectLevelSet
                    || displayNameSet
                    || approvalSummaryTemplateSet
                    || resultSummaryTemplateSet
                    || parameterLabelsSet
                    || resultLabelsSet;
        }
    }

    public static AdminToolResponse toAdminResponse(McpToolEntity row) {
        return new AdminToolResponse(
                row.getId(),
                row.getFunctionName(),
                row.getDescription() != null ? row.getDescription() : "",
                row.getInputSchema() != null ? row.getInputSchema() : Map.of(),
                row.getOutputSchema() != null ? row.getOutputSchema() : Map.of(),
                row.getServerId(),
                row.getRemoteName(),
                Boolean.TRUE.equals(row.getRequiresApproval()),
                Boolean.TRUE.equals(row.getBoundToMainAgent()),
                normalizeSideEffectLevel(row.getSideEffectLevel()),
                row.getDisplayName(),
                row.getApprovalSummaryTemplate(),
                row.getResultSummaryTemplate(),
                safeStringMap(row.getParameterLabels()),
                safeStringMap(row.getResultLabels()));
    }

    public static ToolSideEffectLevel normalizeSideEffectLevel(ToolSideEffectLevel level) {
        return level != null ? level : ToolSideEffectLevel.UNKNOWN;
    }

    public static ToolSideEffectLevel validateSideEffectLevel(ToolSideEffectLevel value) {
        if (value == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_metadata_invalid");
        }
        return value;
    }

    private static Map<String, String> safeStringMap(Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(raw));
    }

    public static String validateDisplayName(String value) {
        if (value == null) {
            return null;
        }
        if (CommonUtils.containsControlChar(value)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_metadata_invalid");
        }
        String normalized = value.trim();
        if (normalized.isEmpty() || normalized.length() > MAX_TOOL_DISPLAY_NAME_LENGTH) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_metadata_invalid");
        }
        return normalized;
    }

    public static String validateApprovalSummaryTemplate(String value) {
        if (value == null) {
            return null;
        }
        if (CommonUtils.containsControlChar(value, true)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_metadata_invalid");
        }
        String normalized = value.trim();
        if (normalized.isEmpty()
                || normalized.length() > MAX_APPROVAL_SUMMARY_TEMPLATE_LENGTH) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_metadata_invalid");
        }
        return normalized;
    }

    public static String validateResultSummaryTemplate(String value) {
        if (value == null) {
            return null;
        }
        if (CommonUtils.containsControlChar(value, true)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_result_template_invalid");
        }
        String normalized = value.trim();
        if (normalized.isEmpty()) {
            return null;
        }
        if (normalized.length() > MAX_RESULT_SUMMARY_TEMPLATE_LENGTH) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_result_template_invalid");
        }
        return normalized;
    }

    public static Map<String, String> validateLabelsMapping(Map<String, String> value) {
        if (value == null) {
            return Map.of();
        }
        if (value.size() > MAX_PARAMETER_LABELS_COUNT) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_metadata_invalid");
        }
        Map<String, String> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : value.entrySet()) {
            String rawKey = entry.getKey();
            String rawLabel = entry.getValue();
            if (rawKey == null || rawLabel == null) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_metadata_invalid");
            }
            if (CommonUtils.containsControlChar(rawKey) || CommonUtils.containsControlChar(rawLabel)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_metadata_invalid");
            }
            String key = rawKey.trim();
            String label = rawLabel.trim();
            if (key.isEmpty()
                    || key.length() > MAX_PARAMETER_LABEL_KEY_LENGTH
                    || label.isEmpty()
                    || label.length() > MAX_PARAMETER_LABEL_VALUE_LENGTH
                    || normalized.containsKey(key)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_metadata_invalid");
            }
            normalized.put(key, label);
        }
        return Collections.unmodifiableMap(normalized);
    }

    /**
     * 将格式化工具参数/结果条目转换为前端卡片展示结构。
     */
    public static List<Map<String, Object>> toFormattedArgumentMaps(
            List<FormattedToolArgument> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        return items.stream()
                .map(
                        item -> {
                            Map<String, Object> map = new LinkedHashMap<>();
                            map.put("key", item.key());
                            map.put("label", item.label());
                            map.put("value", item.value());
                            return map;
                        })
                .toList();
    }
}
