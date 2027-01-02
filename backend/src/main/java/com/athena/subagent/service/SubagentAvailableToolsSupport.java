package com.athena.subagent.service;

import com.athena.access.enums.ResourceType;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.service.AccessPolicyService;
import com.athena.common.BuiltinToolIds;
import com.athena.common.CommonUtils;
import com.athena.subagent.enums.AvailableToolSourceType;
import com.athena.subagent.mapper.SubagentMapper;
import com.athena.subagent.mapper.SubagentMapper.EnabledMcpServerRow;
import com.athena.subagent.mapper.SubagentMapper.McpToolRow;
import com.athena.subagent.model.SubagentModels;
import com.athena.subagent.model.SubagentModels.AvailableToolGroupResponse;
import com.athena.subagent.model.SubagentModels.AvailableToolItemResponse;
import com.athena.subagent.model.SubagentModels.SubagentAvailableToolsResponse;
import com.athena.web.DomainException;

import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 子智能体可选外部 MCP 工具目录组装与工具白名单校验协作者。
 */
final class SubagentAvailableToolsSupport {

    private static final String GROUP_KEY_MCP = "mcp";
    private static final String GROUP_LABEL_MCP = "MCP 外部工具";

    private final SubagentMapper subagentMapper;
    private final AccessPolicyService accessPolicyService;

    SubagentAvailableToolsSupport(
            SubagentMapper subagentMapper, AccessPolicyService accessPolicyService) {
        this.subagentMapper = subagentMapper;
        this.accessPolicyService = accessPolicyService;
    }

    SubagentAvailableToolsResponse listAvailableTools(String userId) {
        List<AvailableToolGroupResponse> groups = new ArrayList<>();
        List<AvailableToolItemResponse> mcpItems = loadReadableMcpTools(userId);
        if (!mcpItems.isEmpty()) {
            groups.add(new AvailableToolGroupResponse(GROUP_KEY_MCP, GROUP_LABEL_MCP, mcpItems));
        }
        return new SubagentAvailableToolsResponse(groups);
    }

    List<String> validateAndVerifyAllowedTools(@Nullable List<String> raw) {
        List<String> normalized = normalizeAndValidateAllowedTools(raw);
        List<String> externalIds = extractExternalToolIds(normalized);
        if (!externalIds.isEmpty()) {
            List<String> foundIds = subagentMapper.selectExistingMcpToolIds(externalIds);
            if (foundIds.size() != externalIds.size()) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "subagent_allowed_tools_invalid");
            }
            List<String> templatedIds = subagentMapper.selectTemplatedMcpToolIds(externalIds);
            if (templatedIds.size() != externalIds.size()) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "subagent_mcp_tool_templates_required");
            }
        }
        return externalIds;
    }

    static List<String> normalizeAndValidateAllowedTools(@Nullable List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Set<String> deduped = new LinkedHashSet<>();
        for (String item : raw) {
            deduped.add(validateSingleToolId(item));
        }
        if (deduped.size() > SubagentModels.MAX_SUBAGENT_ALLOWED_TOOLS) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_allowed_tools_invalid");
        }
        return List.copyOf(deduped);
    }

    private static List<String> extractExternalToolIds(List<String> toolIds) {
        List<String> external = new ArrayList<>();
        for (String id : toolIds) {
            if (!BuiltinToolIds.isDefaultSubagentTool(id)) {
                external.add(id);
            }
        }
        return List.copyOf(external);
    }

    private static String validateSingleToolId(@Nullable String raw) {
        String toolId = CommonUtils.trimToNull(raw);
        if (toolId == null
                || toolId.length() > SubagentModels.MAX_SUBAGENT_TOOL_ID_LENGTH
                || CommonUtils.containsControlChar(toolId, false)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_allowed_tools_invalid");
        }
        if (SubagentModels.FORBIDDEN_TOOL_IDS.contains(toolId)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "subagent_tool_forbidden");
        }
        return toolId;
    }

    @SuppressWarnings("null")
    private List<AvailableToolItemResponse> loadReadableMcpTools(String userId) {
        List<EnabledMcpServerRow> servers = subagentMapper.selectEnabledMcpServers();
        if (servers.isEmpty()) {
            return List.of();
        }
        List<ResourceAccessTarget> candidates =
                servers.stream()
                        .map(
                                s ->
                                        new ResourceAccessTarget(
                                                ResourceType.MCP_SERVER,
                                                s.id(),
                                                s.visibilityScope(),
                                                null,
                                                s.ownerDepartmentId()))
                        .toList();
        List<ResourceAccessTarget> readable =
                accessPolicyService.filterReadableTargets(
                        userId, ResourceType.MCP_SERVER, candidates);
        if (readable.isEmpty()) {
            return List.of();
        }
        Map<String, EnabledMcpServerRow> serverMap = new LinkedHashMap<>();
        for (EnabledMcpServerRow s : servers) {
            serverMap.put(s.id(), s);
        }
        List<String> serverIds = readable.stream().map(ResourceAccessTarget::resourceId).toList();
        List<McpToolRow> tools = subagentMapper.selectMcpToolsByServerIds(serverIds);
        return tools.stream().map(t -> toMcpToolItem(t, serverMap.get(t.serverId()))).toList();
    }

    private static AvailableToolItemResponse toMcpToolItem(
            McpToolRow tool, @Nullable EnabledMcpServerRow server) {
        return new AvailableToolItemResponse(
                tool.id(),
                tool.functionName(),
                tool.description() != null ? tool.description() : "",
                AvailableToolSourceType.MCP,
                Boolean.TRUE.equals(tool.requiresApproval()),
                tool.serverId(),
                server != null ? server.name() : null);
    }
}
