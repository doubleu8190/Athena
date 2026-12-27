package com.athena.graph.timetravel;

import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphDefinitionEntity;
import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.mapper.GraphDefinitionMapper;
import com.athena.graph.core.BuiltInGraphIds;
import com.athena.graph.studio.BuiltInCodeGraphBootstrap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class GraphVersionBindingResolver {

    private final GraphDefinitionMapper graphDefinitionMapper;

    @Autowired
    public GraphVersionBindingResolver(GraphDefinitionMapper graphDefinitionMapper) {
        this.graphDefinitionMapper = graphDefinitionMapper;
    }

    public static GraphVersionBindingResolver fallbackOnly() {
        return new GraphVersionBindingResolver(null);
    }

    public String resolveDefaultConversationVersionId() {
        if (graphDefinitionMapper != null) {
            GraphDefinitionEntity def = graphDefinitionMapper.selectBySlug(
                    BuiltInCodeGraphBootstrap.CONVERSATION_GRAPH_SLUG);
            if (def != null && hasText(def.getActiveVersionId())) {
                return def.getActiveVersionId().trim();
            }
        }
        return BuiltInGraphIds.CONVERSATION_GRAPH_VERSION_ID;
    }

    public String resolveForNewRun(ThreadEntity thread, ThreadBranchEntity branch) {
        if (branch != null && hasText(branch.getGraphVersionId())) {
            return branch.getGraphVersionId().trim();
        }
        if (thread != null && hasText(thread.getDefaultGraphVersionId())) {
            return thread.getDefaultGraphVersionId().trim();
        }
        return resolveDefaultConversationVersionId();
    }

    public String resolveForFork(
            ThreadEntity thread,
            ThreadBranchEntity sourceBranch,
            CheckpointEntity targetCheckpoint,
            String overrideGraphVersionId) {
        if (hasText(overrideGraphVersionId)) {
            return overrideGraphVersionId.trim();
        }
        if (targetCheckpoint != null && hasText(targetCheckpoint.getGraphVersionId())) {
            return targetCheckpoint.getGraphVersionId().trim();
        }
        if (sourceBranch != null && hasText(sourceBranch.getGraphVersionId())) {
            return sourceBranch.getGraphVersionId().trim();
        }
        if (thread != null && hasText(thread.getDefaultGraphVersionId())) {
            return thread.getDefaultGraphVersionId().trim();
        }
        return resolveDefaultConversationVersionId();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
