package com.athena.graph.declarative;

import com.athena.config.properties.SecurityProperties;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.systemprompt.mapper.SystemPromptVersionMapper;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

@Component
public class SpringGraphReferenceLookup implements GraphReferenceLookup {

    private final GraphVersionMapper graphVersionMapper;
    private final LlmModelProfileVersionMapper modelProfileVersionMapper;
    private final SystemPromptVersionMapper promptVersionMapper;
    private final SecurityProperties securityProperties;

    @Autowired
    public SpringGraphReferenceLookup(
            GraphVersionMapper graphVersionMapper,
            @Nullable LlmModelProfileVersionMapper modelProfileVersionMapper,
            @Nullable SystemPromptVersionMapper promptVersionMapper,
            @Nullable SecurityProperties securityProperties) {
        this.graphVersionMapper = graphVersionMapper;
        this.modelProfileVersionMapper = modelProfileVersionMapper;
        this.promptVersionMapper = promptVersionMapper;
        this.securityProperties = securityProperties;
    }

    @Override
    public boolean modelProfileExists(String modelProfileId) {
        if (modelProfileVersionMapper == null || modelProfileId == null || modelProfileId.isBlank()) {
            return true;
        }
        return modelProfileVersionMapper.selectById(modelProfileId) != null;
    }

    @Override
    public boolean promptVersionExists(String promptVersionId) {
        if (promptVersionMapper == null || promptVersionId == null || promptVersionId.isBlank()) {
            return true;
        }
        return promptVersionMapper.selectById(promptVersionId) != null;
    }

    @Override
    public boolean toolPatternMatchesAny(String toolPattern) {
        return toolPattern != null && !toolPattern.isBlank();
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
        if (securityProperties == null || securityProperties.identityBoundParams() == null) {
            return Set.of("operator_id", "auditor_no", "applicant_no", "user_id");
        }
        return Set.copyOf(securityProperties.identityBoundParams().keySet());
    }
}
