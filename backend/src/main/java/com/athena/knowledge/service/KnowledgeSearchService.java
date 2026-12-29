package com.athena.knowledge.service;

import com.athena.access.enums.VisibilityScope;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.store.GraphStore;
import com.athena.common.store.StoreAccessContext;
import com.athena.common.store.StoreSearchHit;
import com.athena.config.properties.KnowledgeWorkerProperties;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.client.RemoteRerankClient;
import com.athena.knowledge.client.RemoteRerankClient.RerankException;
import com.athena.knowledge.client.RemoteRerankClient.RerankItem;
import com.athena.knowledge.entity.KnowledgeBaseEntity;
import com.athena.knowledge.enums.ChunkLocatorKind;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper.ChunkProjection;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeSearchHit;
import com.athena.knowledge.model.KnowledgeModels.SearchHit;
import com.athena.knowledge.model.KnowledgeModels.SearchResult;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.knowledge.pipeline.TextChunker;
import com.athena.llm.client.TokenCounter;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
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

    private static final Comparator<SearchHit> RANK_ORDER =
            Comparator.comparingDouble(SearchHit::rank)
                    .reversed()
                    .thenComparing(SearchHit::documentId)
                    .thenComparingInt(SearchHit::chunkOrdinal);

    private static final Logger log = LoggerFactory.getLogger(KnowledgeSearchService.class);

    private final KnowledgeService knowledgeService;
    private final KnowledgeBaseMapper baseMapper;
    private final KnowledgeChunkMapper chunkMapper;
    private final ChineseTokenizer tokenizer;
    private final RemoteEmbeddingClient embeddingClient;
    private final TokenCounter tokenCounter;
    private final double semanticMinScore;
    private final RemoteRerankClient rerankClient;
    private final QdrantClient qdrant;
    private final GraphStore graphStore;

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
        this.baseMapper = baseMapper;
        this.chunkMapper = chunkMapper;
        this.tokenizer = tokenizer;
        this.embeddingClient = embeddingClient;
        this.tokenCounter = tokenCounter;
        this.semanticMinScore = workerProperties.semanticMinScore();
        this.rerankClient = rerankClient;
        this.qdrant = qdrant;
        this.graphStore = graphStore;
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
            List<StoreSearchHit> hits =
                    graphStore.search(
                            List.of("org", "default", "knowledge"),
                            query.trim(),
                            Map.of(),
                            Math.max(1, limit),
                            effectiveAccess);
            if (allowedBases == null) {
                return hits;
            }
            Set<String> allowedSet = Set.copyOf(allowedBases);
            return hits.stream()
                    .filter(hit ->
                            hit.item().namespace().size() >= 4
                                    && allowedSet.contains(hit.item().namespace().get(3)))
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

        List<String> effectiveBases =
                filterByPolicyBoundary(
                        resolveInitialReadableBases(owner, baseIds, skipAccessCheck));
        if (effectiveBases == null || effectiveBases.isEmpty()) {
            return new SearchResult(List.of(), List.of(), List.of());
        }

        List<KnowledgeChunkMapper.VisibleVersion> versions =
                chunkMapper.visibleVersions(owner, effectiveBases);
        if (versions.isEmpty()) {
            return new SearchResult(List.of(), List.of(), List.of());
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
            return new SearchResult(List.of(), List.of(), List.of());
        }

        long started = System.nanoTime();
        boolean useBaseScope = versions.size() > MAX_VERSION_SCOPE_FILTER;
        List<QdrantClient.RankedPoint> candidates =
                executeQdrantQuery(
                        useBaseScope, effectiveBases, versions, keywords, vector, profileId);
        List<SearchHit> ordered = hydrateRankedHits(owner, baseIds, candidates, channels);
        log.info(
                "knowledge_qdrant_search versions={} scope={} candidates={} rejected={}"
                    + " elapsed_ms={}",
                versions.size(),
                useBaseScope ? "base" : "version",
                candidates.size(),
                candidates.size() - ordered.size(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));

        return finalizeHits(
                normalizedQuery,
                ordered,
                limit,
                contextBudget,
                rerankEnabled,
                scoreThreshold,
                channels,
                degraded);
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
        Set<String> initialReadable = knowledgeService.filterReadableBaseIds(owner, baseIds);
        if (!skipAccessCheck && !initialReadable.containsAll(baseIds)) {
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

    private SearchResult finalizeHits(
            String normalizedQuery,
            List<SearchHit> ordered,
            int limit,
            int contextBudget,
            boolean rerankEnabled,
            Double scoreThreshold,
            List<String> channels,
            List<String> degraded) {
        List<SearchHit> reranked =
                rerankEnabled
                        ? rerankOrFallback(
                                normalizedQuery, ordered, limit, channels, degraded, scoreThreshold)
                        : ordered;
        if (scoreThreshold != null
                && Double.isFinite(scoreThreshold)
                && !channels.contains("rerank")) {
            reranked = reranked.stream().filter(hit -> hit.rank() >= scoreThreshold).toList();
        }
        List<SearchHit> merged = mergeAdjacentHits(reranked);
        List<SearchHit> bounded = applyContextBudget(merged, contextBudget);
        List<SearchHit> finalHits = bounded.size() > limit ? bounded.subList(0, limit) : bounded;
        return new SearchResult(
                finalHits, List.copyOf(channels), List.copyOf(new LinkedHashSet<>(degraded)));
    }

    /**
     * 解析 Agent 默认或显式指定的检索知识库范围： - requestedBaseIds != null 且空列表：返回 Optional.empty()（关闭知识库检索）； -
     * requestedBaseIds != null 且非空：按权限过滤后返回； - requestedBaseIds == null：返回项目绑定库 ∪
     * 用户可读的部门库与公司公共库（按项目>部门>公司优先级去重，上限 20）。
     */
    public Optional<List<String>> resolveSearchableBaseIds(
            String ownerId, String projectId, List<String> requestedBaseIds) {
        String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
        if (requestedBaseIds != null) {
            return resolveExplicitBaseIds(owner, requestedBaseIds);
        }
        return resolveDefaultBaseIds(owner, projectId);
    }

    private Optional<List<String>> resolveExplicitBaseIds(
            String owner, List<String> requestedBaseIds) {
        if (requestedBaseIds.isEmpty()) {
            return Optional.empty();
        }
        List<String> deduped = List.copyOf(new LinkedHashSet<>(requestedBaseIds));
        if (deduped.size() > MAX_SEARCH_BASES) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_scope_unavailable");
        }
        Set<String> readable = knowledgeService.filterReadableBaseIds(owner, deduped);
        List<String> effective = deduped.stream().filter(readable::contains).toList();
        return effective.isEmpty() ? Optional.empty() : Optional.of(effective);
    }

    private Optional<List<String>> resolveDefaultBaseIds(String owner, String projectId) {
        Set<String> ordered = new LinkedHashSet<>();
        addProjectBases(owner, projectId, ordered);
        addSharedBases(owner, ordered);
        if (ordered.isEmpty()) {
            return Optional.empty();
        }
        List<String> result = new ArrayList<>(ordered);
        if (result.size() > MAX_SEARCH_BASES) {
            result = result.subList(0, MAX_SEARCH_BASES);
        }
        return Optional.of(Collections.unmodifiableList(result));
    }

    private void addProjectBases(String owner, String projectId, Set<String> ordered) {
        if (projectId == null || projectId.isBlank()) {
            return;
        }
        try {
            for (KnowledgeBaseResponse b : knowledgeService.listProjectBases(owner, projectId)) {
                ordered.add(b.id());
            }
        } catch (DomainException ignored) {
            // 项目不存在或无权时跳过项目库
        }
    }

    @SuppressWarnings("null")
    private void addSharedBases(String owner, Set<String> ordered) {
        // 合并当前用户可读的部门库与公司公共库（不自动混入未绑项目的个人库）
        List<KnowledgeBaseEntity> sharedCandidates =
                baseMapper.selectList(
                        new LambdaQueryWrapper<KnowledgeBaseEntity>()
                                .isNull(KnowledgeBaseEntity::getDeletedAt)
                                .in(
                                        KnowledgeBaseEntity::getVisibilityScope,
                                        List.of(
                                                VisibilityScope.DEPARTMENT.value(),
                                                VisibilityScope.RESTRICTED.value(),
                                                VisibilityScope.COMPANY.value()))
                                .orderByDesc(KnowledgeBaseEntity::getUpdatedAt));
        List<KnowledgeBaseEntity> readableShared =
                knowledgeService.filterReadableBases(owner, sharedCandidates);
        // 部门库与指定范围库优先于公司库
        for (KnowledgeBaseEntity kb : readableShared) {
            if (kb.getVisibilityScope() == VisibilityScope.DEPARTMENT
                    || kb.getVisibilityScope() == VisibilityScope.RESTRICTED) {
                ordered.add(kb.getId());
            }
        }
        for (KnowledgeBaseEntity kb : readableShared) {
            if (kb.getVisibilityScope() == VisibilityScope.COMPANY) {
                ordered.add(kb.getId());
            }
        }
    }

    private List<SearchHit> rerankOrFallback(
            String query,
            List<SearchHit> hits,
            int limit,
            List<String> channels,
            List<String> degraded,
            Double scoreThreshold) {
        if (!rerankClient.isConfigured() || hits.isEmpty()) {
            return hits;
        }
        int count = Math.min(hits.size(), Math.max(limit, rerankClient.getCandidateLimit()));
        List<SearchHit> candidates = hits.subList(0, count);
        List<String> documents =
                candidates.stream()
                        .map(hit ->
                                TextChunker.buildIndexText(
                                        hit.text(), primaryLocator(hit), hit.title()))
                        .toList();
        long startNanos = System.nanoTime();
        try {
            List<RerankItem> results = rerankClient.rerank(query, documents, count);
            Double minScore = scoreThreshold != null ? scoreThreshold : rerankClient.getMinScore();
            List<SearchHit> reranked = filterRerankResults(candidates, results, minScore);
            channels.add("rerank");
            return reranked;
        } catch (Exception e) {
            String code =
                    e instanceof RerankException re ? re.getCode() : e.getClass().getSimpleName();
            log.warn(
                    "Knowledge rerank failed, falling back to RRF ordering: code={}, candidates={},"
                        + " elapsedMs={}",
                    code,
                    count,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
            degraded.add("rerank_unavailable");
            return hits;
        }
    }

    private static List<SearchHit> filterRerankResults(
            List<SearchHit> candidates, List<RerankItem> results, Double minScore) {
        List<SearchHit> reranked = new ArrayList<>(results.size());
        for (RerankItem item : results) {
            if (minScore != null && Double.isFinite(minScore) && item.relevanceScore() < minScore) {
                continue;
            }
            SearchHit hit = candidates.get(item.index());
            reranked.add(hit.withRanking(item.relevanceScore(), hit.channels()));
        }
        return reranked;
    }

    private static List<SearchHit> mergeAdjacentHits(List<SearchHit> hits) {
        Map<String, List<SearchHit>> byDocVer = new LinkedHashMap<>();
        for (SearchHit hit : hits) {
            byDocVer.computeIfAbsent(
                            hit.documentId() + ":" + hit.versionId(), k -> new ArrayList<>())
                    .add(hit);
        }
        List<SearchHit> merged = new ArrayList<>();
        for (List<SearchHit> group : byDocVer.values()) {
            mergeGroup(group, merged);
        }
        merged.sort(RANK_ORDER);
        return merged;
    }

    @SuppressWarnings("null")
    private static void mergeGroup(List<SearchHit> group, List<SearchHit> merged) {
        group.sort(Comparator.comparingInt(SearchHit::chunkOrdinal));
        SearchHit current = null;
        for (SearchHit hit : group) {
            if (current != null && hit.chunkOrdinal() == current.chunkOrdinal() + 1) {
                current = combineAdjacent(current, hit);
            } else {
                if (current != null) {
                    merged.add(current);
                }
                current = hit;
            }
        }
        if (current != null) {
            merged.add(current);
        }
    }

    private static SearchHit combineAdjacent(SearchHit current, SearchHit next) {
        List<ChunkLocator> locs = new ArrayList<>(current.locators());
        locs.addAll(next.locators());
        Set<String> chans = new LinkedHashSet<>(current.channels());
        chans.addAll(next.channels());
        List<String> cids = new ArrayList<>(current.chunkIds());
        cids.addAll(next.chunkIds());
        return new SearchHit(
                current.chunkId(),
                current.documentId(),
                current.versionId(),
                current.title(),
                current.text() + "\n" + next.text(),
                List.copyOf(locs),
                List.copyOf(chans),
                Math.max(current.rank(), next.rank()),
                next.chunkOrdinal(),
                List.copyOf(cids),
                current.knowledgeBaseId());
    }

    private List<SearchHit> applyContextBudget(List<SearchHit> hits, int budget) {
        int remaining = budget;
        List<SearchHit> result = new ArrayList<>();
        for (SearchHit hit : hits) {
            int tokens = TextChunker.countTokens(tokenCounter, hit.text());
            if (tokens <= remaining) {
                result.add(hit);
                remaining -= tokens;
                if (remaining == 0) {
                    break;
                }
            } else if (remaining > 0) {
                appendTruncatedHit(hit, remaining, result);
                break;
            } else {
                break;
            }
        }
        return result;
    }

    private void appendTruncatedHit(SearchHit hit, int remaining, List<SearchHit> result) {
        int prefixLen = TextChunker.largestTokenPrefix(tokenCounter, hit.text(), remaining);
        if (prefixLen > 0) {
            result.add(
                    new SearchHit(
                            hit.chunkId(),
                            hit.documentId(),
                            hit.versionId(),
                            hit.title(),
                            hit.text().substring(0, prefixLen),
                            hit.locators(),
                            hit.channels(),
                            hit.rank(),
                            hit.chunkOrdinal(),
                            hit.chunkIds(),
                            hit.knowledgeBaseId()));
        }
    }

    private static ChunkLocator primaryLocator(SearchHit hit) {
        List<ChunkLocator> locators = hit.locators();
        return locators != null && !locators.isEmpty() ? locators.get(0) : null;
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
}
