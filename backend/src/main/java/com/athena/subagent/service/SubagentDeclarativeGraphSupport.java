package com.athena.subagent.service;

import com.athena.common.CommonUtils;
import com.athena.common.PatchField;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.enums.SubagentExecutionMode;
import com.athena.subagent.model.SubagentModels;
import com.athena.subagent.model.SubagentModels.SubagentUpdateRequest;
import com.athena.web.DomainException;

import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;

/**
 * 声明式图子智能体的提示词与图绑定校验协作者。
 */
final class SubagentDeclarativeGraphSupport {

    private final GraphVersionResolver graphVersionResolver;

    SubagentDeclarativeGraphSupport(GraphVersionResolver graphVersionResolver) {
        this.graphVersionResolver = graphVersionResolver;
    }

    static String resolveCreateSystemPrompt(
            SubagentExecutionMode executionMode, @Nullable String rawPrompt) {
        if (executionMode != SubagentExecutionMode.DECLARATIVE_GRAPH) {
            return SubagentService.validateSystemPrompt(rawPrompt);
        }
        if (rawPrompt == null) {
            return "";
        }
        return validateDeclarativeSystemPrompt(rawPrompt);
    }

    static String validateDeclarativeSystemPrompt(String rawPrompt) {
        String trimmed = rawPrompt.trim();
        if (trimmed.length() > SubagentModels.MAX_SUBAGENT_SYSTEM_PROMPT_LENGTH) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_system_prompt_invalid");
        }
        return trimmed;
    }

    SubagentExecutionMode applyExecutionModeAndGraphUpdates(
            SubagentEntity entity, SubagentUpdateRequest req) {
        if (req.executionMode() != null) {
            entity.setExecutionMode(req.executionMode());
        }
        PatchField<String> graphSlugPatch = PatchField.normalize(req.graphSlug());
        if (graphSlugPatch.isSpecified()) {
            entity.setGraphSlug(CommonUtils.trimToNull(graphSlugPatch.orNull()));
        }
        PatchField<String> graphVersionIdPatch = PatchField.normalize(req.graphVersionId());
        if (graphVersionIdPatch.isSpecified()) {
            entity.setGraphVersionId(CommonUtils.trimToNull(graphVersionIdPatch.orNull()));
        }
        SubagentExecutionMode effectiveMode =
                entity.getExecutionMode() != null
                        ? entity.getExecutionMode()
                        : SubagentExecutionMode.REACT;
        if (effectiveMode == SubagentExecutionMode.REACT) {
            entity.setGraphSlug(null);
            entity.setGraphVersionId(null);
        }
        validateDeclarativeGraphBinding(
                effectiveMode, entity.getGraphSlug(), entity.getGraphVersionId());
        return effectiveMode;
    }

    void validateDeclarativeGraphBinding(
            SubagentExecutionMode executionMode,
            @Nullable String graphSlug,
            @Nullable String graphVersionId) {
        if (executionMode != SubagentExecutionMode.DECLARATIVE_GRAPH) {
            return;
        }
        String normalizedSlug = CommonUtils.trimToNull(graphSlug);
        String normalizedVersionId = CommonUtils.trimToNull(graphVersionId);
        if (normalizedSlug == null && normalizedVersionId == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_graph_ref_required");
        }
        var resolved =
                normalizedVersionId != null
                        ? graphVersionResolver.resolveByVersionId(normalizedVersionId)
                        : graphVersionResolver.resolve(normalizedSlug);
        if (resolved.isEmpty()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_graph_not_found");
        }
        if (normalizedVersionId != null && normalizedSlug != null) {
            String actualSlug =
                    graphVersionResolver
                            .resolveGraphSlugByVersionId(normalizedVersionId)
                            .orElse(null);
            if (actualSlug != null && !actualSlug.equals(normalizedSlug)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "subagent_graph_ref_mismatch");
            }
        }
    }
}
