package com.athena.knowledge.service;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.store.GraphStore;
import com.athena.common.store.StoreAccessContext;
import com.athena.common.store.StoreSearchHit;
import com.athena.config.properties.KnowledgeWorkerProperties;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.client.RemoteRerankClient;
import com.athena.knowledge.enums.ChunkLocatorKind;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper.ChunkProjection;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeSearchHit;
import com.athena.knowledge.model.KnowledgeModels.SearchHit;
import com.athena.knowledge.model.KnowledgeModels.SearchResult;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.llm.client.TokenCounter;
import com.athena.web.DomainException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** 知识库混合检索（Qdrant BM25 + 向量 + RRF 融合 + 可选 Rerank 重排 + 邻接合并 + 上下文预算）与切片读取服务。 */
@Service
public class KnowledgeSearchService {

    public static final int MAX_SEARCH_BASES = 20;
    public static final int CHANNEL_CANDIDATE_LIMIT = 40;
    public static final int MAX_VERSION_SCOPE_FILTER = 2000;
    private static final int MAX_QUERY_LENGTH = 4000;
    private static final int MAX_SEARCH_LIMIT = 20;
    private static final int STORE_SEARCH_OVERSAMPLE_FACTOR = 4;
    private static final int STORE_SEARCH_MAX_FETCH_LIMIT = 100;
    private static final int KNOWLEDGE_BASE_NAMESPACE_INDEX = 3;
    private static final int KNOWLEDGE_BASE_NAMESPACE_MIN_SIZE =
            KNOWLEDGE_BASE_NAMESPACE_INDEX + 1;

    private static final Logger log = LoggerFactory.getLogger(KnowledgeSearchService.class);

    private final KnowledgeService knowledgeService;
    private final KnowledgeChunkMapper chunkMapper;
    private final ChineseTokenizer tokenizer;
    private final RemoteEmbeddingClient embeddingClient;
    private final double semanticMinScore;
    private final QdrantClient qdrant;
    private final GraphStore graphStore;
    private final KnowledgeRerankPacker rerankPacker;
    private final KnowledgeScopeResolver scopeResolver;

    @Autowired
    public KnowledgeSearchService(
            KnowledgeService knowledgeService,
            KnowledgeBaseMapper baseMapper,
            KnowledgeChunkMapper chunkMapper,
            ChineseTokenizer tokenizer,
            RemoteEmbeddingClient embeddingClient,
            TokenCounter tokenCounter,
            KnowledgeWorkerProperties workerProperties,
            RemoteRerankClient rerankClient,
            QdrantClient qdrant,
            GraphStore graphStore) {
        this.knowledgeService = knowledgeService;
        this.chunkMapper = chunkMapper;
        this.tokenizer = tokenizer;
        this.embeddingClient = embeddingClient;
        this.semanticMinScore = workerProperties.semanticMinScore();
        this.qdrant = qdrant;
        this.graphStore = graphStore;
        this.rerankPacker = new KnowledgeRerankPacker(rerankClient, tokenCounter);
        this.scopeResolver = new KnowledgeScopeResolver(knowledgeService, baseMapper, MAX_SEARCH_BASES);
    }

    public List<StoreSearchHit> searchViaGraphStore(
            String ownerId,
            List<String> baseIds,
            String query,
            int limit,
            StoreAccessContext accessContext) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        StoreAccessContext effectiveAccess =
                accessContext != null
                        ? accessContext
                        : StoreAccessContext.user(ownerId, "default", Set.of(), Set.of());
        List<String> allowedBases = filterByPolicyBoundary(baseIds);
        if (allowedBases != null && allowedBases.isEmpty()) {
            return List.of();
        }
        if (allowedBases == null || allowedBases.size() > 1) {
            int safeLimit = Math.max(1, limit);
            int fetchLimit =
                    allowedBases == null
                            ? safeLimit
                            : Math.min(
                                    safeLimit * STORE_SEARCH_OVERSAMPLE_FACTOR,
                                    STORE_SEARCH_MAX_FETCH_LIMIT);
            List<StoreSearchHit> hits =
                    graphStore.search(
                            List.of("org", "default", "knowledge"),
                            query.trim(),
                            Map.of(),
                            fetchLimit,
                            effectiveAccess);
            if (allowedBases == null) {
                return hits;
            }
            Set<String> allowedSet = Set.copyOf(allowedBases);
            return hits.stream()
                    .filter(
                            hit ->
                                    hit.item().namespace().size()
                                                    >= KNOWLEDGE_BASE_NAMESPACE_MIN_SIZE
                                            && allowedSet.contains(
                                                    hit.item()
                                                            .namespace()
                                                            .get(KNOWLEDGE_BASE_NAMESPACE_INDEX)))
                    .limit(safeLimit)
                    .toList();
        }
        return graphStore.search(
                List.of("org", "default", "knowledge", allowedBases.getFirst()),
                query.trim(),
                Map.of(),
                Math.max(1, limit),
                effectiveAccess);
    }

    /** 读取单个知识片段详情。 */
    public KnowledgeSearchHit getChunk(String ownerId, String baseId, String chunkId) {
        String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
        knowledgeService.requireReadableBase(owner, baseId);
        ChunkProjection row = chunkMapper.getVisibleChunk(owner, baseId, chunkId);
        if (row == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "chunk_not_found");
        }
        SearchHit hit = toSearchHit(row, List.of());
        return KnowledgeSearchHit.fromDomain(hit);
    }

    /** 在指定知识库集合内执行关键词与语义双路混合检索。 */
    public SearchResult search(
            String ownerId,
            List<String> baseIds,
            String query,
            int limit,
            int contextBudget,
            boolean skipAccessCheck) {
        return search(ownerId, baseIds, query, limit, contextBudget, skipAccessCheck, true, null);
    }

    public SearchResult search(
            String ownerId,
            List<String> baseIds,
            String query,
            int limit,
            int contextBudget,
            boolean skipAccessCheck,
            boolean rerankEnabled,
            Double scoreThreshold) {
        String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
        String normalizedQuery = validateSearchParams(baseIds, query, limit, contextBudget);

        long started = System.nanoTime();
        HybridRecallRaw raw =
                executeHybridRecall(owner, baseIds, normalizedQuery, skipAccessCheck);
        if (!raw.executed()) {
            return new SearchResult(List.of(), List.of(), raw.degraded());
        }
        log.info(
                "knowledge_qdrant_search run_id={} versions={} scope={} candidates={} rejected={}"
                    + " elapsed_ms={}",
                currentRunId(),
                raw.versionsCount(),
                raw.useBaseScope() ? "base" : "version",
                raw.candidatesCount(),
                raw.candidatesCount() - raw.ordered().size(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));

        return rerankPacker.finalizeHits(
                new KnowledgeRerankPacker.FinalizeHitsCommand(
                        normalizedQuery,
                        raw.ordered(),
                        limit,
                        contextBudget,
                        rerankEnabled,
                        scoreThreshold,
                        raw.channels(),
                        raw.degraded()));
    }

    /**
     * 对指定知识库执行关键词与向量混合召回，并按当前运行策略边界过滤可见范围。
     */
    public RecallResult retrieveCandidates(
            String ownerId,
            List<String> baseIds,
            String query,
            int candidateLimit,
            AccessCheckMode accessCheckMode) {
        boolean skipAccessCheck = accessCheckMode == AccessCheckMode.PREVERIFIED_BASE_IDS;
        long started = System.nanoTime();
        String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
        int effectiveLimit = Math.max(1, Math.min(candidateLimit, CHANNEL_CANDIDATE_LIMIT));
        String normalizedQuery = validateQueryAndBases(baseIds, query);

        HybridRecallRaw raw =
                executeHybridRecall(owner, baseIds, normalizedQuery, skipAccessCheck);
        if (!raw.executed()) {
            return new RecallResult(
                    List.of(),
                    raw.effectiveBases(),
                    List.of(),
                    List.copyOf(new LinkedHashSet<>(raw.degraded())),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        }

        List<SearchHit> truncated =
                raw.ordered().size() > effectiveLimit
                        ? List.copyOf(raw.ordered().subList(0, effectiveLimit))
                        : List.copyOf(raw.ordered());
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        log.info(
                "knowledge_qdrant_recall run_id={} versions={} scope={} candidates={} returned={}"
                    + " elapsed_ms={}",
                currentRunId(),
                raw.versionsCount(),
                raw.useBaseScope() ? "base" : "version",
                raw.candidatesCount(),
                truncated.size(),
                elapsedMs);
        return new RecallResult(
                truncated,
                raw.effectiveBases(),
                List.copyOf(raw.channels()),
                List.copyOf(new LinkedHashSet<>(raw.degraded())),
                elapsedMs);
    }

    private HybridRecallRaw executeHybridRecall(
            String owner,
            List<String> baseIds,
            String normalizedQuery,
            boolean skipAccessCheck) {
        List<String> effectiveBases =
                filterByPolicyBoundary(
                        resolveInitialReadableBases(owner, baseIds, skipAccessCheck));
        if (effectiveBases == null || effectiveBases.isEmpty()) {
            return new HybridRecallRaw(
                    false, List.of(), List.of(), new ArrayList<>(), new ArrayList<>(), 0, false, 0);
        }

        List<KnowledgeChunkMapper.VisibleVersion> versions =
                chunkMapper.visibleVersions(owner, effectiveBases);
        if (versions.isEmpty()) {
            return new HybridRecallRaw(
                    false,
                    List.copyOf(effectiveBases),
                    List.of(),
                    new ArrayList<>(),
                    new ArrayList<>(),
                    0,
                    false,
                    0);
        }

        String profileId = embeddingClient.profileId();
        String keywords = tokenizer.buildQueryText(tokenizer.tokenize(normalizedQuery));
        List<String> channels = new ArrayList<>();
        List<String> degraded = new ArrayList<>();
        if (!keywords.isBlank()) {
            channels.add("keyword");
        }
        float[] vector = embedQueryVector(normalizedQuery, versions, profileId, channels, degraded);
        if (channels.isEmpty()) {
            if (!degraded.isEmpty()) {
                throw new DomainException(
                        HttpStatus.SERVICE_UNAVAILABLE, "knowledge_search_unavailable");
            }
            return new HybridRecallRaw(
                    false,
                    List.copyOf(effectiveBases),
                    List.of(),
                    channels,
                    degraded,
                    versions.size(),
                    false,
                    0);
        }

        boolean useBaseScope = versions.size() > MAX_VERSION_SCOPE_FILTER;
        List<QdrantClient.RankedPoint> candidates =
                executeQdrantQuery(
                        useBaseScope, effectiveBases, versions, keywords, vector, profileId);
        List<SearchHit> ordered = hydrateRankedHits(owner, effectiveBases, candidates, channels);
        return new HybridRecallRaw(
                true,
                List.copyOf(effectiveBases),
                ordered,
                channels,
                degraded,
                versions.size(),
                useBaseScope,
                candidates.size());
    }

    /**
     * 对多路召回候选执行 RRF 融合去重、可选精排、相邻分块合并与 Token 预算裁剪。
     */
    public RerankPackResult rerankAndPack(RerankPackRequest request) {
        return rerankPacker.rerankAndPack(request);
    }

    private String validateQueryAndBases(List<String> baseIds, String query) {
        String normalizedQuery = query != null ? query.trim() : "";
        if (normalizedQuery.isEmpty() || normalizedQuery.length() > MAX_QUERY_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "search_request_invalid");
        }
        if (baseIds == null || baseIds.isEmpty() || baseIds.size() > MAX_SEARCH_BASES) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_base_ids_invalid");
        }
        return normalizedQuery;
    }

    private List<String> filterByPolicyBoundary(List<String> baseIds) {
        if (baseIds == null) {
            return null;
        }
        CapabilityPolicy policy =
                ExecutionRuntimeScope.currentOptional()
                        .map(ctx -> ctx.security().rootPolicy())
                        .orElse(null);
        if (policy == null || policy.dataBoundary() == null) {
            return baseIds;
        }
        return baseIds.stream()
                .filter(kbId -> policy.dataBoundary().allowsKnowledgeBase(kbId))
                .toList();
    }

    private String validateSearchParams(
            List<String> baseIds, String query, int limit, int contextBudget) {
        String normalizedQuery = query != null ? query.trim() : "";
        if (normalizedQuery.isEmpty()
                || normalizedQuery.length() > MAX_QUERY_LENGTH
                || limit < 1
                || limit > MAX_SEARCH_LIMIT
                || contextBudget < KnowledgeWorkerProperties.MIN_CONTEXT_BUDGET
                || contextBudget > KnowledgeWorkerProperties.MAX_CONTEXT_BUDGET) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "search_request_invalid");
        }
        if (baseIds == null || baseIds.isEmpty() || baseIds.size() > MAX_SEARCH_BASES) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_base_ids_invalid");
        }
        return normalizedQuery;
    }

    private List<String> resolveInitialReadableBases(
            String owner, List<String> baseIds, boolean skipAccessCheck) {
        if (skipAccessCheck) {
            return List.copyOf(baseIds);
        }
        Set<String> initialReadable = knowledgeService.filterReadableBaseIds(owner, baseIds);
        if (!initialReadable.containsAll(baseIds)) {
            throw new DomainException(HttpStatus.NOT_FOUND, "knowledge_base_not_found");
        }
        return baseIds.stream().filter(initialReadable::contains).toList();
    }

    private float[] embedQueryVector(
            String normalizedQuery,
            List<KnowledgeChunkMapper.VisibleVersion> versions,
            String profileId,
            List<String> channels,
            List<String> degraded) {
        float[] vector = null;
        if (embeddingClient.isConfigured()) {
            vector = tryComputeFiniteVector(normalizedQuery, degraded);
        } else {
            degraded.add("semantic_unavailable");
        }
        if (versions.stream().anyMatch(v -> !profileId.equals(v.embeddingProfileId()))) {
            degraded.add("semantic_profile_incompatible");
        }
        if (vector != null) {
            channels.add("semantic");
        }
        return vector;
    }

    private float[] tryComputeFiniteVector(String normalizedQuery, List<String> degraded) {
        try {
            List<float[]> vectors = embeddingClient.embed(List.of(normalizedQuery));
            if (vectors.size() != 1 || vectors.get(0).length != embeddingClient.getDimensions()) {
                degraded.add("embedding_profile_mismatch");
                return null;
            }
            float[] vector = vectors.get(0);
            if (!isAllFinite(vector)) {
                degraded.add("semantic_unavailable");
                return null;
            }
            return vector;
        } catch (Exception e) {
            degraded.add("semantic_unavailable");
            return null;
        }
    }

    private static boolean isAllFinite(float[] vector) {
        for (float value : vector) {
            if (!Float.isFinite(value)) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings("null")
    private List<QdrantClient.RankedPoint> executeQdrantQuery(
            boolean useBaseScope,
            List<String> effectiveBases,
            List<KnowledgeChunkMapper.VisibleVersion> versions,
            String keywords,
            float[] vector,
            String profileId) {
        try {
            if (useBaseScope) {
                return qdrant.query(
                        "base_id",
                        effectiveBases,
                        keywords,
                        vector,
                        profileId,
                        semanticMinScore,
                        CHANNEL_CANDIDATE_LIMIT * 2);
            }
            return qdrant.query(
                    versions.stream().map(KnowledgeChunkMapper.VisibleVersion::versionId).toList(),
                    keywords,
                    vector,
                    profileId,
                    semanticMinScore,
                    CHANNEL_CANDIDATE_LIMIT);
        } catch (QdrantClient.QdrantException e) {
            String cause = e.getCause() != null ? e.getCause().getClass().getSimpleName() : "none";
            log.warn("knowledge_qdrant_search_failed code={} cause={}", e.getMessage(), cause);
            throw new DomainException(
                    HttpStatus.SERVICE_UNAVAILABLE, "knowledge_search_unavailable");
        }
    }

    @SuppressWarnings("null")
    private List<SearchHit> hydrateRankedHits(
            String owner,
            List<String> baseIds,
            List<QdrantClient.RankedPoint> candidates,
            List<String> channels) {
        // Recheck permissions after the remote call; ACLs and active versions may have
        // changed.
        Set<String> readable = knowledgeService.filterReadableBaseIds(owner, baseIds);
        List<String> currentBases = baseIds.stream().filter(readable::contains).toList();
        Map<String, ChunkProjection> rows = new LinkedHashMap<>();
        if (!candidates.isEmpty() && !currentBases.isEmpty()) {
            chunkMapper
                    .activeChunks(
                            owner,
                            currentBases,
                            candidates.stream().map(QdrantClient.RankedPoint::chunkId).toList())
                    .forEach(row -> rows.put(row.id(), row));
        }
        List<String> hitChannels = channels.size() == 2 ? List.of("hybrid") : List.copyOf(channels);
        List<SearchHit> ordered = new ArrayList<>();
        for (QdrantClient.RankedPoint point : candidates) {
            ChunkProjection row = rows.remove(point.chunkId());
            if (row != null) {
                ordered.add(toSearchHit(row, hitChannels).withRanking(point.score(), hitChannels));
            }
        }
        return ordered;
    }

    /**
     * 解析 Agent 默认或显式指定的检索知识库范围： - requestedBaseIds != null 且空列表：返回 Optional.empty()（关闭知识库检索）； -
     * requestedBaseIds != null 且非空：按权限过滤后返回； - requestedBaseIds == null：返回项目绑定库 ∪
     * 用户可读的部门库与公司公共库（按项目>部门>公司优先级去重，上限 20）。
     */
    public Optional<List<String>> resolveSearchableBaseIds(
            String ownerId, @Nullable String projectId, @Nullable List<String> requestedBaseIds) {
        return scopeResolver.resolveSearchableBaseIds(ownerId, projectId, requestedBaseIds);
    }

    private static SearchHit toSearchHit(ChunkProjection row, List<String> channels) {
        ChunkLocator locator =
                row.locator() != null ? row.locator() : new ChunkLocator(ChunkLocatorKind.TEXT);
        return new SearchHit(
                row.id(),
                row.documentId(),
                row.versionId(),
                row.title(),
                row.content(),
                List.of(locator),
                channels,
                0.0,
                row.ordinal() != null ? row.ordinal() : 0,
                List.of(row.id()),
                row.knowledgeBaseId());
    }

    /**
     * 召回阶段的访问校验模式。
     */
    public enum AccessCheckMode {
        VERIFY_READABLE,
        PREVERIFIED_BASE_IDS
    }

    /**
     * 单路或并发混合召回结果。
     */
    public record RecallResult(
            List<SearchHit> hits,
            List<String> searchedBaseIds,
            List<String> channels,
            List<String> degradedReasons,
            long latencyMs) {}

    /**
     * 跨路融合、重排与上下文预算裁剪结果。
     */
    public record RerankPackResult(
            List<SearchHit> hits,
            List<String> channels,
            List<String> degradedReasons,
            List<String> rerankDegradedReasons,
            boolean rerankApplied,
            int inputCandidateCount,
            int dedupedCount,
            int totalTokens,
            long latencyMs) {}

    /**
     * 跨路融合、重排与上下文裁剪请求参数。
     */
    public record RerankPackRequest(
            String query,
            @Nullable List<List<SearchHit>> candidateLists,
            int topK,
            int contextBudgetTokens,
            boolean rerankEnabled,
            @Nullable Double scoreThreshold,
            boolean mergeAdjacent,
            @Nullable List<String> priorChannels,
            @Nullable List<String> priorDegraded) {}

    private static String currentRunId() {
        return ExecutionRuntimeScope.currentOptional()
                .map(ctx -> ctx.identity().runId())
                .filter(id -> id != null && !id.isBlank())
                .orElse("-");
    }

    private record HybridRecallRaw(
            boolean executed,
            List<String> effectiveBases,
            List<SearchHit> ordered,
            List<String> channels,
            List<String> degraded,
            int versionsCount,
            boolean useBaseScope,
            int candidatesCount) {}
}
