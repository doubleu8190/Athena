package com.athena.knowledge.service;

import com.athena.common.Hashes;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.graph.declarative.RagNodeContract;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.nodes.BuiltInRagGraphBootstrap;
import com.athena.knowledge.service.RagGraphModels.RagExecuteRequest;
import com.athena.knowledge.service.RagGraphModels.RagRetrievalOptions;
import com.athena.llm.service.ModelProfileService;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;

import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 声明式 RAG 图执行前置解析、语料指纹计算与初始输入构造协作者。
 */
final class RagGraphPreparationSupport {

    private static final String CORPUS_EMPTY = "empty_corpus";
    private static final String CORPUS_EMPTY_VERSIONS = "empty_versions";

    private final GraphVersionResolver graphVersionResolver;
    private final KnowledgeSearchService searchService;
    private final KnowledgeChunkMapper chunkMapper;
    private final ModelProfileService modelProfileService;

    RagGraphPreparationSupport(
            GraphVersionResolver graphVersionResolver,
            KnowledgeSearchService searchService,
            KnowledgeChunkMapper chunkMapper,
            ModelProfileService modelProfileService) {
        this.graphVersionResolver = graphVersionResolver;
        this.searchService = searchService;
        this.chunkMapper = chunkMapper;
        this.modelProfileService = modelProfileService;
    }

    CompiledGraph resolveGraph(RagExecuteRequest request) {
        String requestedSlug =
                request.graphSlug() == null || request.graphSlug().isBlank()
                        ? null
                        : request.graphSlug().trim();
        String requestedVersionId =
                request.graphVersionId() == null || request.graphVersionId().isBlank()
                        ? null
                        : request.graphVersionId().trim();
        if (requestedVersionId != null) {
            CompiledGraph compiled =
                    graphVersionResolver
                            .resolveByVersionId(requestedVersionId)
                            .orElseThrow(
                                    () ->
                                            new DomainException(
                                                    HttpStatus.NOT_FOUND, "rag_graph_not_found"));
            if (requestedSlug != null) {
                String actualSlug =
                        graphVersionResolver
                                .resolveGraphSlugByVersionId(requestedVersionId)
                                .orElse(null);
                if (actualSlug != null && !actualSlug.equals(requestedSlug)) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "rag_graph_ref_mismatch");
                }
            }
            return compiled;
        }
        String graphSlug =
                requestedSlug == null ? BuiltInRagGraphBootstrap.RAG_GRAPH_SLUG : requestedSlug;
        return graphVersionResolver
                .resolve(graphSlug)
                .orElseThrow(
                        () -> new DomainException(HttpStatus.NOT_FOUND, "rag_graph_not_found"));
    }

    String resolveAndValidateModelProfileId(AuthContext actor, @Nullable String requestedId) {
        String profileId;
        if (requestedId != null && !requestedId.isBlank()) {
            profileId = requestedId.trim();
        } else {
            var listed = modelProfileService.listWithDefault(actor, null, true);
            if (listed == null
                    || listed.defaultProfileId() == null
                    || listed.defaultProfileId().isBlank()) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "model_profile_id_required");
            }
            profileId = listed.defaultProfileId();
        }
        modelProfileService.resolveRuntimeCredentials(profileId);
        return profileId;
    }

    String computeCorpusFingerprint(
            String ownerId, @Nullable String projectId, @Nullable List<String> requestedBaseIds) {
        List<String> baseIds =
                searchService
                        .resolveSearchableBaseIds(ownerId, projectId, requestedBaseIds)
                        .orElse(List.of());
        if (baseIds.isEmpty()) {
            return Hashes.sha256Hex(CORPUS_EMPTY);
        }
        List<KnowledgeChunkMapper.VisibleVersion> versions =
                chunkMapper.visibleVersions(ownerId, baseIds);
        if (versions == null || versions.isEmpty()) {
            return Hashes.sha256Hex(CORPUS_EMPTY_VERSIONS);
        }
        String canonical =
                versions.stream()
                        .sorted(
                                Comparator.comparing(KnowledgeChunkMapper.VisibleVersion::versionId)
                                        .thenComparing(
                                                v ->
                                                        v.embeddingProfileId() == null
                                                                ? ""
                                                                : v.embeddingProfileId()))
                        .map(
                                v ->
                                        v.versionId()
                                                + ":"
                                                + (v.embeddingProfileId() == null
                                                        ? ""
                                                        : v.embeddingProfileId()))
                        .collect(Collectors.joining("|"));
        return Hashes.sha256Hex(canonical);
    }

    static Map<String, Object> buildInitialInput(RagExecuteRequest request) {
        Map<String, Object> input = new LinkedHashMap<>();
        String query = request.userQuery().trim();
        input.put(RagNodeContract.CHANNEL_USER_QUERY, query);
        input.put(RagNodeContract.CHANNEL_USER_TEXT, query);
        if (request.knowledgeBaseIds() != null) {
            input.put(RagNodeContract.INPUT_KNOWLEDGE_BASE_IDS_KEY, request.knowledgeBaseIds());
        }
        if (request.projectId() != null && !request.projectId().isBlank()) {
            input.put(RagNodeContract.INPUT_PROJECT_ID_KEY, request.projectId().trim());
        }
        if (request.retrievalOptions() != null && !request.retrievalOptions().isEmpty()) {
            input.put(
                    RagNodeContract.RETRIEVAL_OPTIONS_KEY,
                    request.retrievalOptions().toOptionMap());
        }
        return input;
    }

    static void validateRetrievalOptions(@Nullable RagRetrievalOptions options) {
        if (options == null || options.isEmpty()) {
            return;
        }
        validateRange(options.topK(), RagNodeContract.MIN_TOP_K, RagNodeContract.MAX_TOP_K);
        validateRange(
                options.contextBudgetTokens(),
                RagNodeContract.MIN_CONTEXT_BUDGET_TOKENS,
                RagNodeContract.MAX_CONTEXT_BUDGET_TOKENS);
        Double scoreThreshold = options.scoreThreshold();
        if (scoreThreshold != null && !Double.isFinite(scoreThreshold)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "retrieval_options_invalid");
        }
    }

    private static void validateRange(@Nullable Integer value, int min, int max) {
        if (value == null) {
            return;
        }
        if (value < min || value > max) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "retrieval_options_invalid");
        }
    }
}
