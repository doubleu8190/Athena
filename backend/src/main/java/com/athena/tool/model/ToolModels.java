package com.athena.tool.model;

import com.athena.mcp.entity.McpToolEntity;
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

    private ToolModels() {}

    public static final int MAX_TOOL_DISPLAY_NAME_LENGTH = 120;
    public static final int MAX_APPROVAL_SUMMARY_TEMPLATE_LENGTH = 500;
    public static final int MAX_PARAMETER_LABELS_COUNT = 50;
    public static final int MAX_PARAMETER_LABEL_KEY_LENGTH = 128;
    public static final int MAX_PARAMETER_LABEL_VALUE_LENGTH = 120;

    public static final String SIDE_EFFECT_READ_ONLY = "READ_ONLY";
    public static final String SIDE_EFFECT_WRITE = "WRITE";
    public static final String SIDE_EFFECT_UNKNOWN = "UNKNOWN";
    public static final Set<String> VALID_SIDE_EFFECT_LEVELS =
            Set.of(SIDE_EFFECT_READ_ONLY, SIDE_EFFECT_WRITE, SIDE_EFFECT_UNKNOWN);

    public record PublicToolResponse(String toolId, String displayName, String description) {}

    public record AdminToolResponse(
            String toolId,
            String functionName,
            String description,
            Map<String, Object> inputSchema,
            String serverId,
            String remoteName,
            boolean requiresApproval,
            String sideEffectLevel,
            String displayName,
            String approvalSummaryTemplate,
            Map<String, String> parameterLabels,
            Map<String, String> resultLabels) {

        public AdminToolResponse(
                String toolId,
                String modelName,
                String description,
                Map<String, Object> inputSchema,
                String serverId,
                String remoteName,
                boolean requiresApproval,
                String displayName,
                String approvalSummaryTemplate,
                Map<String, String> parameterLabels,
                Map<String, String> resultLabels) {
            this(
                    toolId,
                    modelName,
                    description,
                    inputSchema,
                    serverId,
                    remoteName,
                    requiresApproval,
                    SIDE_EFFECT_UNKNOWN,
                    displayName,
                    approvalSummaryTemplate,
                    parameterLabels,
                    resultLabels);
        }
    }

    public record PublicToolListResponse(
            List<PublicToolResponse> items, long total, int page, int pageSize) {}

    public record AdminToolListResponse(
            List<AdminToolResponse> items, long total, int page, int pageSize) {}

    public record ToolBatchApprovalRequest(List<String> toolIds, Boolean requiresApproval) {}

    public record AdminToolBatchApprovalResponse(
            int updatedCount, List<AdminToolResponse> items) {}

    public record FormattedToolArgument(String key, String label, String value) {}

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
            boolean sideEffectLevelSet,
            String sideEffectLevel,
            boolean displayNameSet,
            String displayName,
            boolean approvalSummaryTemplateSet,
            String approvalSummaryTemplate,
            boolean parameterLabelsSet,
            Map<String, String> parameterLabels,
            boolean resultLabelsSet,
            Map<String, String> resultLabels) {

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
                    displayNameSet,
                    displayName,
                    approvalSummaryTemplateSet,
                    approvalSummaryTemplate,
                    parameterLabelsSet,
                    parameterLabels,
                    resultLabelsSet,
                    resultLabels);
        }

        public static ToolMetadataPatch fromJsonNode(JsonNode body) {
            if (body == null || !body.isObject() || body.isEmpty()) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
            }
            Set<String> allowed =
                    Set.of(
                            "requires_approval",
                            "side_effect_level",
                            "display_name",
                            "approval_summary_template",
                            "parameter_labels",
                            "result_labels");
            var fieldNames = body.fieldNames();
            while (fieldNames.hasNext()) {
                if (!allowed.contains(fieldNames.next())) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                }
            }

            boolean requiresApprovalSet = body.has("requires_approval");
            Boolean requiresApproval = null;
            if (requiresApprovalSet) {
                JsonNode ra = body.get("requires_approval");
                if (ra.isNull() || !ra.isBoolean()) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                }
                requiresApproval = ra.asBoolean();
            }

            boolean sideEffectLevelSet = body.has("side_effect_level");
            String sideEffectLevel = null;
            if (sideEffectLevelSet) {
                JsonNode sel = body.get("side_effect_level");
                if (sel.isNull() || !sel.isTextual() || sel.asText().isBlank()) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                }
                sideEffectLevel = sel.asText();
            }

            boolean displayNameSet = body.has("display_name");
            String displayName = null;
            if (displayNameSet) {
                JsonNode dn = body.get("display_name");
                if (!dn.isNull()) {
                    if (!dn.isTextual()) {
                        throw new DomainException(
                                HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                    }
                    displayName = dn.asText();
                }
            }

            boolean templateSet = body.has("approval_summary_template");
            String template = null;
            if (templateSet) {
                JsonNode tpl = body.get("approval_summary_template");
                if (!tpl.isNull()) {
                    if (!tpl.isTextual()) {
                        throw new DomainException(
                                HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                    }
                    template = tpl.asText();
                }
            }

            boolean paramLabelsSet = body.has("parameter_labels");
            Map<String, String> paramLabels = null;
            if (paramLabelsSet) {
                paramLabels = parseStringMap(body.get("parameter_labels"));
            }

            boolean resultLabelsSet = body.has("result_labels");
            Map<String, String> resultLabels = null;
            if (resultLabelsSet) {
                resultLabels = parseStringMap(body.get("result_labels"));
            }

            return new ToolMetadataPatch(
                    requiresApprovalSet,
                    requiresApproval,
                    sideEffectLevelSet,
                    sideEffectLevel,
                    displayNameSet,
                    displayName,
                    templateSet,
                    template,
                    paramLabelsSet,
                    paramLabels,
                    resultLabelsSet,
                    resultLabels);
        }

        public boolean hasUpdates() {
            return requiresApprovalSet
                    || sideEffectLevelSet
                    || displayNameSet
                    || approvalSummaryTemplateSet
                    || parameterLabelsSet
                    || resultLabelsSet;
        }

        private static Map<String, String> parseStringMap(JsonNode node) {
            if (node == null || node.isNull()) {
                return null;
            }
            if (!node.isObject()) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
            }
            Map<String, String> map = new LinkedHashMap<>();
            var fields = node.fields();
            while (fields.hasNext()) {
                var e = fields.next();
                if (!e.getValue().isTextual()) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                }
                map.put(e.getKey(), e.getValue().asText());
            }
            return map;
        }
    }

    public static PublicToolResponse toPublicResponse(McpToolEntity row) {
        return new PublicToolResponse(
                row.getId(),
                row.getDisplayName(),
                row.getDescription() != null ? row.getDescription() : "");
    }

    public static AdminToolResponse toAdminResponse(McpToolEntity row) {
        return new AdminToolResponse(
                row.getId(),
                row.getFunctionName(),
                row.getDescription() != null ? row.getDescription() : "",
                row.getInputSchemaJson() != null ? row.getInputSchemaJson() : Map.of(),
                row.getServerId(),
                row.getRemoteName(),
                Boolean.TRUE.equals(row.getRequiresApproval()),
                normalizeSideEffectLevel(row.getSideEffectLevel()),
                row.getDisplayName(),
                row.getApprovalSummaryTemplate(),
                safeStringMap(row.getParameterLabelsJson()),
                safeStringMap(row.getResultLabelsJson()));
    }

    public static String normalizeSideEffectLevel(String raw) {
        if (raw == null || raw.isBlank()) {
            return SIDE_EFFECT_UNKNOWN;
        }
        String normalized = raw.trim().toUpperCase(java.util.Locale.ROOT);
        return VALID_SIDE_EFFECT_LEVELS.contains(normalized) ? normalized : SIDE_EFFECT_UNKNOWN;
    }

    public static String validateSideEffectLevel(String value) {
        if (value == null || value.isBlank()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_metadata_invalid");
        }
        String normalized = value.trim().toUpperCase(java.util.Locale.ROOT);
        if (!VALID_SIDE_EFFECT_LEVELS.contains(normalized)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_metadata_invalid");
        }
        return normalized;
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
        for (int i = 0; i < value.length(); i++) {
            if (Character.getType(value.charAt(i)) == Character.CONTROL) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_metadata_invalid");
            }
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
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.getType(ch) == Character.CONTROL
                    && ch != '\n'
                    && ch != '\r'
                    && ch != '\t') {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_metadata_invalid");
            }
        }
        String normalized = value.trim();
        if (normalized.isEmpty()
                || normalized.length() > MAX_APPROVAL_SUMMARY_TEMPLATE_LENGTH) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_metadata_invalid");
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
            if (containsControlChar(rawKey) || containsControlChar(rawLabel)) {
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

    private static boolean containsControlChar(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.getType(s.charAt(i)) == Character.CONTROL) {
                return true;
            }
        }
        return false;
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
