package com.athena.mcp.service;

import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.mcp.client.McpTransportClient;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.mcp.model.McpModels;
import com.athena.mcp.model.McpModels.DiscoveredMcpTool;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.model.McpModels.McpServerToolListResponse;
import com.athena.mcp.model.McpModels.McpServerToolResponse;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

@Service
public class McpToolDiscoveryService {

    private static final int TOOL_WRITE_BATCH_SIZE = 200;

    public record PreparedTool(
            String toolId,
            String functionName,
            String remoteName,
            String description,
            Map<String, Object> inputSchema,
            Map<String, Object> outputSchema,
            ToolSideEffectLevel sideEffectLevel) {}

    private final McpToolMapper toolMapper;
    private final McpTransportClient transportClient;

    @Autowired
    public McpToolDiscoveryService(McpToolMapper toolMapper, McpTransportClient transportClient) {
        this.toolMapper = toolMapper;
        this.transportClient = transportClient;
    }

    public List<PreparedTool> discoverAndPrepare(
            String serverId,
            McpServerConfig config,
            Map<String, String> secrets,
            Function<String, String> idFactory) {
        return prepareTools(transportClient.discover(serverId, config, secrets), idFactory);
    }

    public List<PreparedTool> prepareTools(
            List<DiscoveredMcpTool> discovered, Function<String, String> idFactory) {
        Set<String> seenRemoteNames = new HashSet<>();
        List<PreparedTool> prepared = new ArrayList<>(discovered.size());
        for (DiscoveredMcpTool tool : discovered) {
            if (!seenRemoteNames.add(tool.remoteName())) {
                throw new DomainException(HttpStatus.CONFLICT, "mcp_tool_conflict");
            }
            String toolId = idFactory.apply("tool");
            if (!toolId.startsWith("tool_")) {
                throw new DomainException(
                        HttpStatus.INTERNAL_SERVER_ERROR, "mcp_tool_id_factory_invalid");
            }
            String uuidHex = toolId.substring("tool_".length());
            String functionName = McpModels.FUNCTION_NAME_PREFIX + uuidHex;
            prepared.add(
                    new PreparedTool(
                            toolId,
                            functionName,
                            tool.remoteName(),
                            tool.description(),
                            tool.inputSchema(),
                            tool.outputSchema(),
                            McpModels.normalizeSideEffectLevel(tool.sideEffectLevel())));
        }
        return prepared;
    }

    public void insertTools(String serverId, List<PreparedTool> preparedTools, Instant createdAt) {
        if (preparedTools == null || preparedTools.isEmpty()) {
            return;
        }
        List<McpToolEntity> entities = new ArrayList<>(preparedTools.size());
        for (PreparedTool tool : preparedTools) {
            entities.add(newToolEntity(serverId, tool, createdAt));
        }
        insertToolEntitiesBatch(entities);
    }

    @SuppressWarnings("null")
    public void alignServerToolsInTx(
            String serverId, List<PreparedTool> desiredTools, Instant now) {
        List<McpToolEntity> existingRows =
                toolMapper.selectList(
                        new LambdaQueryWrapper<McpToolEntity>()
                                .eq(McpToolEntity::getServerId, serverId));
        Map<String, McpToolEntity> existingByRemote = new HashMap<>(existingRows.size());
        Set<String> desiredRemoteNames = new HashSet<>(desiredTools.size());
        for (PreparedTool pt : desiredTools) {
            desiredRemoteNames.add(pt.remoteName());
        }
        List<String> obsoleteToolIds = new ArrayList<>();
        for (McpToolEntity old : existingRows) {
            if (!desiredRemoteNames.contains(old.getRemoteName())) {
                obsoleteToolIds.add(old.getId());
            } else {
                existingByRemote.put(old.getRemoteName(), old);
            }
        }
        if (!obsoleteToolIds.isEmpty()) {
            for (int start = 0; start < obsoleteToolIds.size(); start += TOOL_WRITE_BATCH_SIZE) {
                int end = Math.min(start + TOOL_WRITE_BATCH_SIZE, obsoleteToolIds.size());
                toolMapper.delete(
                        new LambdaQueryWrapper<McpToolEntity>()
                                .in(McpToolEntity::getId, obsoleteToolIds.subList(start, end)));
            }
        }
        List<McpToolEntity> toolsToInsert = new ArrayList<>();
        List<McpToolEntity> toolsToUpdate = new ArrayList<>();
        for (PreparedTool tool : desiredTools) {
            McpToolEntity existing = existingByRemote.get(tool.remoteName());
            if (existing == null) {
                toolsToInsert.add(newToolEntity(serverId, tool, now));
            } else {
                // 仅更新描述与 Schema，避免整行写回覆盖管理员并发保存的审批开关与展示元信息
                existing.setDescription(tool.description());
                existing.setInputSchema(tool.inputSchema());
                existing.setOutputSchema(tool.outputSchema());
                toolsToUpdate.add(existing);
            }
        }
        for (int start = 0; start < toolsToUpdate.size(); start += TOOL_WRITE_BATCH_SIZE) {
            int end = Math.min(start + TOOL_WRITE_BATCH_SIZE, toolsToUpdate.size());
            toolMapper.updateDiscoveredFieldsBatch(toolsToUpdate.subList(start, end));
        }
        if (!toolsToInsert.isEmpty()) {
            insertToolEntitiesBatch(toolsToInsert);
        }
    }

    @SuppressWarnings("null")
    public McpServerToolListResponse listServerTools(String serverId, int page, int pageSize) {
        long offset = (long) (page - 1) * pageSize;
        Long total =
                toolMapper.selectCount(
                        new LambdaQueryWrapper<McpToolEntity>()
                                .eq(McpToolEntity::getServerId, serverId));
        long totalCount = total != null ? total : 0L;
        if (totalCount == 0L || offset >= totalCount) {
            return new McpServerToolListResponse(List.of(), totalCount, page, pageSize);
        }
        List<McpToolEntity> rows =
                toolMapper.selectList(
                        new LambdaQueryWrapper<McpToolEntity>()
                                .eq(McpToolEntity::getServerId, serverId)
                                .orderByAsc(McpToolEntity::getCreatedAt)
                                .orderByAsc(McpToolEntity::getId)
                                .last("LIMIT " + pageSize + " OFFSET " + offset));
        List<McpServerToolResponse> items =
                rows.stream().map(McpModels::toServerToolResponse).toList();
        return new McpServerToolListResponse(items, totalCount, page, pageSize);
    }

    private void insertToolEntitiesBatch(List<McpToolEntity> entities) {
        for (int start = 0; start < entities.size(); start += TOOL_WRITE_BATCH_SIZE) {
            int end = Math.min(start + TOOL_WRITE_BATCH_SIZE, entities.size());
            toolMapper.insertBatch(entities.subList(start, end));
        }
    }

    private static McpToolEntity newToolEntity(
            String serverId, PreparedTool tool, Instant createdAt) {
        McpToolEntity entity = new McpToolEntity();
        entity.setId(tool.toolId());
        entity.setServerId(serverId);
        entity.setRemoteName(tool.remoteName());
        entity.setFunctionName(tool.functionName());
        entity.setDescription(tool.description());
        entity.setInputSchema(tool.inputSchema());
        entity.setOutputSchema(tool.outputSchema());
        entity.setRequiresApproval(false);
        entity.setSideEffectLevel(McpModels.normalizeSideEffectLevel(tool.sideEffectLevel()));
        entity.setSupportsIdempotencyKey(false);
        entity.setDisplayName(null);
        entity.setApprovalSummaryTemplate(null);
        entity.setCreatedAt(createdAt);
        return entity;
    }
}
