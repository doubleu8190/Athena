package com.athena.run.graph;

import com.athena.config.properties.SecurityProperties;
import com.athena.graph.declarative.GraphReferenceLookup;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.common.policy.ToolPatternMatcher;
import com.athena.tool.runtime.AthenaToolPolicies;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.systemprompt.mapper.SystemPromptVersionMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class SpringGraphReferenceLookup implements GraphReferenceLookup {

    private static final Set<String> BUILTIN_REGISTERED_TOOLS;

    static {
        Set<String> tools = new LinkedHashSet<>(AthenaToolPolicies.MAIN_AGENT_BASE_TOOLS);
        tools.add("builtin_knowledge_search");
        tools.add("knowledge_search");
        tools.add("builtin_sandbox_execute");
        tools.add("sandbox_execute");
        tools.add("builtin_skill_load");
        tools.add("skill_load");
        tools.add("builtin_skill_execute");
        tools.add("skill_execute");
        BUILTIN_REGISTERED_TOOLS = Set.copyOf(tools);
    }

    private final GraphVersionMapper graphVersionMapper;
    private final LlmModelProfileVersionMapper modelProfileVersionMapper;
    private final SystemPromptVersionMapper promptVersionMapper;
    private final SecurityProperties securityProperties;
    private final McpToolMapper mcpToolMapper;
    private final McpServerMapper mcpServerMapper;

    @Autowired
    public SpringGraphReferenceLookup(
            GraphVersionMapper graphVersionMapper,
            LlmModelProfileVersionMapper modelProfileVersionMapper,
            SystemPromptVersionMapper promptVersionMapper,
            SecurityProperties securityProperties,
            McpToolMapper mcpToolMapper,
            McpServerMapper mcpServerMapper) {
        this.graphVersionMapper = graphVersionMapper;
        this.modelProfileVersionMapper = modelProfileVersionMapper;
        this.promptVersionMapper = promptVersionMapper;
        this.securityProperties = securityProperties;
        this.mcpToolMapper = mcpToolMapper;
        this.mcpServerMapper = mcpServerMapper;
    }

    @Override
    public boolean modelProfileExists(String modelProfileId) {
        if (modelProfileId == null || modelProfileId.isBlank()) {
            return true;
        }
        return modelProfileVersionMapper.selectById(modelProfileId) != null;
    }

    @Override
    public boolean promptVersionExists(String promptVersionId) {
        if (promptVersionId == null || promptVersionId.isBlank()) {
            return true;
        }
        return promptVersionMapper.selectById(promptVersionId) != null;
    }

    @Override
    public boolean toolPatternMatchesAny(String toolPattern) {
        if (toolPattern == null || toolPattern.isBlank()) {
            return false;
        }
        String pattern = toolPattern.trim();
        if ("*".equals(pattern)) {
            return true;
        }
        for (String builtin : BUILTIN_REGISTERED_TOOLS) {
            if (ToolPatternMatcher.patternMatchesText(pattern, builtin)) {
                return true;
            }
        }
        Set<String> activeServerIds = loadActiveServerIds();
        List<McpToolEntity> tools = mcpToolMapper.selectList(null);
        if (tools != null) {
            for (McpToolEntity tool : tools) {
                if (!activeServerIds.contains(tool.getServerId())) {
                    continue;
                }
                if (matchesMcpTool(pattern, tool)) {
                    return true;
                }
            }
        }
        return false;
    }

    private Set<String> loadActiveServerIds() {
        List<McpServerEntity> servers = mcpServerMapper.selectList(
                new LambdaQueryWrapper<McpServerEntity>().isNull(McpServerEntity::getDeletedAt));
        Set<String> ids = new LinkedHashSet<>();
        if (servers != null) {
            for (McpServerEntity server : servers) {
                if (server.getId() != null) {
                    ids.add(server.getId());
                }
            }
        }
        return ids;
    }

    private boolean matchesMcpTool(String pattern, McpToolEntity tool) {
        if (tool.getId() != null && ToolPatternMatcher.patternMatchesText(pattern, tool.getId())) {
            return true;
        }
        if (tool.getFunctionName() != null
                && ToolPatternMatcher.patternMatchesText(pattern, tool.getFunctionName())) {
            return true;
        }
        if (tool.getRemoteName() != null
                && ToolPatternMatcher.patternMatchesText(pattern, tool.getRemoteName())) {
            return true;
        }
        if (tool.getServerId() != null) {
            if (ToolPatternMatcher.patternMatchesText(pattern, "mcp:" + tool.getServerId() + ":*")) {
                return true;
            }
            if (tool.getFunctionName() != null
                    && ToolPatternMatcher.patternMatchesText(
                            pattern, "mcp:" + tool.getServerId() + ":" + tool.getFunctionName())) {
                return true;
            }
            if (tool.getRemoteName() != null
                    && ToolPatternMatcher.patternMatchesText(
                            pattern, "mcp:" + tool.getServerId() + ":" + tool.getRemoteName())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Optional<SubgraphRefInfo> findSubgraphByVersionId(String graphVersionId) {
        GraphVersionEntity entity = graphVersionMapper.selectById(graphVersionId);
        if (entity == null) {
            return Optional.empty();
        }
        return Optional.of(new SubgraphRefInfo(
                entity.getGraphId(), entity.getId(), entity.getStatus(), entity.getSpec()));
    }

    @Override
    public Optional<SubgraphRefInfo> findLatestPublishedSubgraphBySlug(String slug) {
        GraphVersionEntity entity = graphVersionMapper.selectLatestPublishedBySlug(slug);
        if (entity == null) {
            return Optional.empty();
        }
        return Optional.of(new SubgraphRefInfo(
                entity.getGraphId(), entity.getId(), entity.getStatus(), entity.getSpec()));
    }

    @Override
    public Set<String> identityBoundParams() {
        if (securityProperties.identityBoundParams() == null) {
            return Set.of("operator_id", "auditor_no", "applicant_no", "user_id");
        }
        return Set.copyOf(securityProperties.identityBoundParams().keySet());
    }
}
