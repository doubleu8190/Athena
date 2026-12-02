package com.athena.knowledge.service;

import com.athena.access.model.VisibilityScope;
import com.athena.config.AthenaProperties;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.client.RemoteRerankClient;
import com.athena.knowledge.client.RemoteRerankClient.RerankException;
import com.athena.knowledge.client.RemoteRerankClient.RerankItem;
import com.athena.knowledge.entity.KnowledgeBaseEntity;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper.ChunkProjection;
import com.athena.knowledge.model.KnowledgeModels;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 知识库混合检索（全文 + pgvector HNSW 语义 + RRF 融合 + 可选 Rerank 重排 + 邻接合并 + 上下文预算）与切片读取服务。
 */
@Service
public class KnowledgeSearchService {

    public static final int MAX_SEARCH_BASES = 20;
    public static final int CHANNEL_CANDIDATE_LIMIT = 40;

    private static final Logger log = LoggerFactory.getLogger(KnowledgeSearchService.class);

    private final KnowledgeService knowledgeService;
    private final KnowledgeBaseMapper baseMapper;
    private final KnowledgeChunkMapper chunkMapper;
    private final ChineseTokenizer tokenizer;
    private final RemoteEmbeddingClient embeddingClient;
    private final TokenCounter tokenCounter;
    private final double semanticMinScore;
    private final RemoteRerankClient rerankClient;

    @Autowired
    public KnowledgeSearchService(
            KnowledgeService knowledgeService,
            KnowledgeBaseMapper baseMapper,
            KnowledgeChunkMapper chunkMapper,
            ChineseTokenizer tokenizer,
            RemoteEmbeddingClient embeddingClient,
            TokenCounter tokenCounter,
            AthenaProperties properties,
            RemoteRerankClient rerankClient) {
        this(
                knowledgeService,
                baseMapper,
                chunkMapper,
                tokenizer,
                embeddingClient,
                tokenCounter,
                properties != null && properties.getWorkers() != null
                        ? properties.getWorkers().getKnowledge().getSemanticMinScore()
                        : KnowledgeModels.DEFAULT_SEMANTIC_MIN_SCORE,
                rerankClient);
    }

    KnowledgeSearchService(
            KnowledgeService knowledgeService,
            KnowledgeBaseMapper baseMapper,
            KnowledgeChunkMapper chunkMapper,
            ChineseTokenizer tokenizer,
            RemoteEmbeddingClient embeddingClient,
            TokenCounter tokenCounter,
            double semanticMinScore) {
        this(
                knowledgeService,
                baseMapper,
                chunkMapper,
                tokenizer,
                embeddingClient,
                tokenCounter,
                semanticMinScore,
                null);
    }

    KnowledgeSearchService(
            KnowledgeService knowledgeService,
            KnowledgeBaseMapper baseMapper,
            KnowledgeChunkMapper chunkMapper,
            ChineseTokenizer tokenizer,
            RemoteEmbeddingClient embeddingClient,
            TokenCounter tokenCounter,
            double semanticMinScore,
            RemoteRerankClient rerankClient) {
        this.knowledgeService = knowledgeService;
        this.baseMapper = baseMapper;
        this.chunkMapper = chunkMapper;
        this.tokenizer = tokenizer;
        this.embeddingClient = embeddingClient;
        this.tokenCounter = tokenCounter;
        this.semanticMinScore = semanticMinScore;
        this.rerankClient = rerankClient;
    }

    /**
     * 读取单个知识片段详情。
     */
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

    /**
     * 在指定知识库集合内执行关键词与语义双路混合检索。
     */
    public SearchResult search(
            String ownerId,
            List<String> baseIds,
            String query,
            int limit,
            int contextBudget,
            boolean skipAccessCheck) {
        String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
        String normalizedQuery = query != null ? query.trim() : "";
        if (normalizedQuery.isEmpty()
                || normalizedQuery.length() > 4000
                || limit < 1
                || limit > 20
                || contextBudget < 1
                || contextBudget > 20_000) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "search_request_invalid");
        }
        if (baseIds == null || baseIds.isEmpty() || baseIds.size() > MAX_SEARCH_BASES) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_base_ids_invalid");
        }

        if (!skipAccessCheck) {
            Set<String> readable = knowledgeService.filterReadableBaseIds(owner, baseIds);
            if (!readable.containsAll(baseIds)) {
                throw new DomainException(HttpStatus.NOT_FOUND, "knowledge_base_not_found");
            }
        }

        String profileId = embeddingClient.profileId();

        // 并行触发关键词检索分支与远程 Embedding 语义检索分支
        CompletableFuture<BranchOutcome> keywordFuture =
                CompletableFuture.supplyAsync(
                        () -> runKeywordBranch(owner, baseIds, normalizedQuery));
        CompletableFuture<BranchOutcome> semanticFuture =
                CompletableFuture.supplyAsync(
                        () -> runSemanticBranch(owner, baseIds, normalizedQuery, profileId));

        BranchOutcome keywordOutcome;
        BranchOutcome semanticOutcome;
        try {
            keywordOutcome = keywordFuture.join();
            semanticOutcome = semanticFuture.join();
        } catch (CompletionException ce) {
            throw new DomainException(
                    HttpStatus.SERVICE_UNAVAILABLE, "knowledge_search_unavailable");
        }

        List<String> channels = new ArrayList<>();
        List<String> degraded = new ArrayList<>();
        Map<String, SearchHit> ranked = new LinkedHashMap<>();
        Map<String, Double> rrfScores = new HashMap<>();

        if (keywordOutcome.errorReason() != null) {
            degraded.add(keywordOutcome.errorReason());
        } else {
            channels.add("keyword");
            accumulateRrf(keywordOutcome.hits(), "keyword", ranked, rrfScores);
        }

        if (semanticOutcome.errorReason() != null) {
            degraded.add(semanticOutcome.errorReason());
        } else {
            channels.add("semantic");
            accumulateRrf(semanticOutcome.hits(), "semantic", ranked, rrfScores);
        }
        if (semanticOutcome.profileDegraded()) {
            degraded.add("semantic_profile_incompatible");
        }

        if (channels.isEmpty()) {
            throw new DomainException(
                    HttpStatus.SERVICE_UNAVAILABLE, "knowledge_search_unavailable");
        }

        List<SearchHit> ordered = new ArrayList<>(ranked.values());
        ordered.sort(
                Comparator.comparingDouble((SearchHit h) -> -rrfScores.getOrDefault(h.chunkId(), 0.0))
                        .thenComparing(SearchHit::documentId)
                        .thenComparingInt(SearchHit::chunkOrdinal));

        // 前置过滤仍处于有效版本且未删除文档的片段，防止并发替换/删除导致脏读与无效重排
        if (!ordered.isEmpty()) {
            List<String> candidateIds = ordered.stream().map(SearchHit::chunkId).toList();
            Set<String> activeIds =
                    Set.copyOf(chunkMapper.filterActiveChunkIds(owner, candidateIds));
            ordered = ordered.stream().filter(h -> activeIds.contains(h.chunkId())).toList();
        }

        Map<String, Double> effectiveScores = rrfScores;
        if (rerankClient != null && rerankClient.isConfigured() && !ordered.isEmpty()) {
            int candidateCount =
                    Math.min(ordered.size(), Math.max(limit, rerankClient.getCandidateLimit()));
            List<SearchHit> rerankCandidates = ordered.subList(0, candidateCount);
            List<String> documents =
                    rerankCandidates.stream()
                            .map(
                                    hit ->
                                            TextChunker.buildIndexText(
                                                    hit.text(), primaryLocator(hit), hit.title()))
                            .toList();
            long startNanos = System.nanoTime();
            try {
                List<RerankItem> reranked =
                        rerankClient.rerank(normalizedQuery, documents, rerankCandidates.size());
                channels.add("rerank");
                Double minScore = rerankClient.getMinScore();
                List<SearchHit> rerankedHits = new ArrayList<>(reranked.size());
                Map<String, Double> rerankScores = new HashMap<>();
                for (RerankItem item : reranked) {
                    if (item.index() < 0 || item.index() >= rerankCandidates.size()) {
                        continue;
                    }
                    if (minScore != null
                            && Double.isFinite(minScore)
                            && item.relevanceScore() < minScore) {
                        continue;
                    }
                    SearchHit hit = rerankCandidates.get(item.index());
                    rerankedHits.add(hit);
                    rerankScores.put(hit.chunkId(), item.relevanceScore());
                }
                ordered = rerankedHits;
                effectiveScores = rerankScores;
            } catch (Exception e) {
                String errorCode =
                        e instanceof RerankException re
                                ? re.getCode()
                                : e.getClass().getSimpleName();
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                log.warn(
                        "Knowledge rerank failed, falling back to RRF ordering: code={}, candidates={}, elapsedMs={}",
                        errorCode,
                        rerankCandidates.size(),
                        elapsedMs);
                degraded.add("rerank_unavailable");
            }
        }

        List<SearchHit> merged = mergeAdjacentHits(ordered, effectiveScores);
        List<SearchHit> bounded = applyContextBudget(merged, contextBudget);

        List<SearchHit> finalHits =
                bounded.size() > limit ? bounded.subList(0, limit) : bounded;
        List<String> dedupedDegraded = List.copyOf(new LinkedHashSet<>(degraded));
        return new SearchResult(finalHits, List.copyOf(channels), dedupedDegraded);
    }

    /**
     * 解析 Agent 默认或显式指定的检索知识库范围：
     * - requestedBaseIds != null 且空列表：返回 Optional.empty()（关闭知识库检索）；
     * - requestedBaseIds != null 且非空：按权限过滤后返回；
     * - requestedBaseIds == null：返回项目绑定库 ∪ 用户可读的部门库与公司公共库（按项目>部门>公司优先级去重，上限 20）。
     */
    public Optional<List<String>> resolveSearchableBaseIds(
            String ownerId, String projectId, List<String> requestedBaseIds) {
        String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
        if (requestedBaseIds != null) {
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

        Set<String> ordered = new LinkedHashSet<>();
        // 1. 项目绑定库优先
        if (projectId != null && !projectId.isBlank()) {
            try {
                for (KnowledgeBaseResponse b : knowledgeService.listProjectBases(owner, projectId)) {
                    ordered.add(b.id());
                }
            } catch (DomainException ignored) {
                // 项目不存在或无权时跳过项目库
            }
        }
        // 2. 合并当前用户可读的部门库与公司公共库（不自动混入未绑项目的个人库）
        List<KnowledgeBaseEntity> sharedCandidates =
                baseMapper.selectList(
                        new LambdaQueryWrapper<KnowledgeBaseEntity>()
                                .isNull(KnowledgeBaseEntity::getDeletedTime)
                                .in(
                                        KnowledgeBaseEntity::getVisibilityScope,
                                        List.of(
                                                VisibilityScope.DEPARTMENT.value(),
                                                VisibilityScope.COMPANY.value()))
                                .orderByDesc(KnowledgeBaseEntity::getUpdatedAt));
        List<KnowledgeBaseEntity> readableShared =
                knowledgeService.filterReadableBases(owner, sharedCandidates);
        // 部门库优先于公司库
        for (KnowledgeBaseEntity kb : readableShared) {
            if (VisibilityScope.DEPARTMENT.value().equals(kb.getVisibilityScope())) {
                ordered.add(kb.getId());
            }
        }
        for (KnowledgeBaseEntity kb : readableShared) {
            if (VisibilityScope.COMPANY.value().equals(kb.getVisibilityScope())) {
                ordered.add(kb.getId());
            }
        }
        if (ordered.isEmpty()) {
            return Optional.empty();
        }
        List<String> result = new ArrayList<>(ordered);
        if (result.size() > MAX_SEARCH_BASES) {
            result = result.subList(0, MAX_SEARCH_BASES);
        }
        return Optional.of(Collections.unmodifiableList(result));
    }

    private record BranchOutcome(
            List<SearchHit> hits, String errorReason, boolean profileDegraded) {}

    private BranchOutcome runKeywordBranch(
            String owner, List<String> baseIds, String query) {
        try {
            List<String> tokens = tokenizer.tokenize(query);
            String tsQuery = tokenizer.buildTsQuery(tokens);
            if (tsQuery.isEmpty()) {
                return new BranchOutcome(List.of(), null, false);
            }
            List<ChunkProjection> rows =
                    chunkMapper.searchKeyword(owner, baseIds, tsQuery, CHANNEL_CANDIDATE_LIMIT);
            List<SearchHit> hits =
                    rows.stream().map(r -> toSearchHit(r, List.of("keyword"))).toList();
            return new BranchOutcome(hits, null, false);
        } catch (Exception e) {
            return new BranchOutcome(List.of(), "keyword_search_unavailable", false);
        }
    }

    private BranchOutcome runSemanticBranch(
            String owner, List<String> baseIds, String query, String profileId) {
        if (!embeddingClient.isConfigured()) {
            return new BranchOutcome(List.of(), "semantic_unavailable", false);
        }
        float[] vector;
        try {
            List<float[]> vectors = embeddingClient.embed(List.of(query));
            if (vectors.size() != 1 || vectors.get(0).length != embeddingClient.getDimensions()) {
                return new BranchOutcome(List.of(), "embedding_profile_mismatch", false);
            }
            vector = vectors.get(0);
        } catch (Exception e) {
            return new BranchOutcome(List.of(), "semantic_unavailable", false);
        }

        try {
            String literal = RemoteEmbeddingClient.toPgVectorLiteral(vector);
            Double maxDistance = semanticMinScore > 0.0 ? (1.0 - semanticMinScore) : null;
            boolean hasIncompatible =
                    chunkMapper.hasIncompatibleProfile(owner, baseIds, profileId) != null;

            List<ChunkProjection> rows =
                    executeSemanticQuery(
                            owner, baseIds, literal, CHANNEL_CANDIDATE_LIMIT, profileId, maxDistance);
            if (hasIncompatible && rows.isEmpty()) {
                if (semanticMinScore > 0.0) {
                    List<ChunkProjection> probe =
                            executeSemanticQuery(owner, baseIds, literal, 1, profileId, null);
                    if (!probe.isEmpty()) {
                        return new BranchOutcome(List.of(), null, true);
                    }
                }
                return new BranchOutcome(List.of(), "semantic_profile_incompatible", false);
            }

            List<SearchHit> hits =
                    rows.stream().map(r -> toSearchHit(r, List.of("semantic"))).toList();
            return new BranchOutcome(hits, null, hasIncompatible);
        } catch (Exception e) {
            return new BranchOutcome(List.of(), "semantic_search_unavailable", false);
        }
    }

    @Transactional(readOnly = true)
    protected List<ChunkProjection> executeSemanticQuery(
            String owner,
            List<String> baseIds,
            String vectorLiteral,
            int limit,
            String profileId,
            Double maxDistance) {
        // 仅在 PostgreSQL 事务局部开启 HNSW 迭代扫描（在测试/非 PG 环境忽略该 SET LOCAL 失败）
        try {
            chunkMapper.enableHnswIterativeScan();
        } catch (Exception ignored) {
            // 非 PostgreSQL 方言或 mock 环境无需中止检索
        }
        return chunkMapper.searchSemantic(
                owner, baseIds, vectorLiteral, limit, profileId, maxDistance);
    }

    private static void accumulateRrf(
            List<SearchHit> hits,
            String channel,
            Map<String, SearchHit> ranked,
            Map<String, Double> scores) {
        for (int i = 0; i < hits.size(); i++) {
            SearchHit hit = hits.get(i);
            int position = i + 1;
            SearchHit previous = ranked.get(hit.chunkId());
            if (previous != null) {
                Set<String> mergedChannels = new LinkedHashSet<>(previous.channels());
                mergedChannels.add(channel);
                ranked.put(
                        hit.chunkId(),
                        new SearchHit(
                                previous.chunkId(),
                                previous.documentId(),
                                previous.versionId(),
                                previous.title(),
                                previous.text(),
                                previous.locators(),
                                List.copyOf(mergedChannels),
                                previous.rank(),
                                previous.chunkOrdinal(),
                                previous.chunkIds(),
                                previous.knowledgeBaseId()));
            } else {
                ranked.put(hit.chunkId(), hit);
            }
            scores.merge(hit.chunkId(), 1.0 / (60 + position), Double::sum);
        }
    }

    private static List<SearchHit> mergeAdjacentHits(
            List<SearchHit> hits, Map<String, Double> scores) {
        Map<String, List<SearchHit>> byDocVer = new LinkedHashMap<>();
        for (SearchHit hit : hits) {
            byDocVer.computeIfAbsent(hit.documentId() + ":" + hit.versionId(), k -> new ArrayList<>())
                    .add(hit);
        }
        List<SearchHit> merged = new ArrayList<>();
        for (List<SearchHit> group : byDocVer.values()) {
            group.sort(Comparator.comparingInt(SearchHit::chunkOrdinal));
            SearchHit current = null;
            double currentScore = 0.0;
            for (SearchHit hit : group) {
                double score = scores.getOrDefault(hit.chunkId(), 0.0);
                if (current != null && hit.chunkOrdinal() == current.chunkOrdinal() + 1) {
                    List<ChunkLocator> locs = new ArrayList<>(current.locators());
                    locs.addAll(hit.locators());
                    Set<String> chans = new LinkedHashSet<>(current.channels());
                    chans.addAll(hit.channels());
                    List<String> cids = new ArrayList<>(current.chunkIds());
                    cids.addAll(hit.chunkIds());
                    currentScore = Math.max(currentScore, score);
                    current =
                            new SearchHit(
                                    current.chunkId(),
                                    current.documentId(),
                                    current.versionId(),
                                    current.title(),
                                    current.text() + "\n" + hit.text(),
                                    List.copyOf(locs),
                                    List.copyOf(chans),
                                    currentScore,
                                    hit.chunkOrdinal(),
                                    List.copyOf(cids),
                                    current.knowledgeBaseId());
                } else {
                    if (current != null) {
                        merged.add(current);
                    }
                    List<String> cids =
                            hit.chunkIds() != null && !hit.chunkIds().isEmpty()
                                    ? hit.chunkIds()
                                    : List.of(hit.chunkId());
                    currentScore = score;
                    current =
                            new SearchHit(
                                    hit.chunkId(),
                                    hit.documentId(),
                                    hit.versionId(),
                                    hit.title(),
                                    hit.text(),
                                    hit.locators(),
                                    hit.channels(),
                                    currentScore,
                                    hit.chunkOrdinal(),
                                    cids,
                                    hit.knowledgeBaseId());
                }
            }
            if (current != null) {
                merged.add(current);
            }
        }
        merged.sort(
                Comparator.comparingDouble((SearchHit h) -> -h.rank())
                        .thenComparing(SearchHit::documentId)
                        .thenComparingInt(SearchHit::chunkOrdinal));
        return merged;
    }

    private List<SearchHit> applyContextBudget(List<SearchHit> hits, int budget) {
        int remaining = budget;
        List<SearchHit> result = new ArrayList<>();
        for (SearchHit hit : hits) {
            int tokens = countTokens(hit.text());
            if (tokens <= remaining) {
                result.add(hit);
                remaining -= tokens;
                if (remaining == 0) {
                    break;
                }
            } else if (remaining > 0) {
                int prefixLen = largestTokenPrefix(hit.text(), remaining);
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
                break;
            } else {
                break;
            }
        }
        return result;
    }

    private int largestTokenPrefix(String text, int budget) {
        int low = 0;
        int high = text.length();
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            if (countTokens(text.substring(0, mid)) <= budget) {
                low = mid;
            } else {
                high = mid - 1;
            }
        }
        return low;
    }

    private int countTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return tokenCounter != null ? tokenCounter.countTokens(text) : text.length();
    }

    private static ChunkLocator primaryLocator(SearchHit hit) {
        List<ChunkLocator> locators = hit.locators();
        return locators != null && !locators.isEmpty() ? locators.get(0) : null;
    }

    private static SearchHit toSearchHit(ChunkProjection row, List<String> channels) {
        ChunkLocator locator = ChunkLocator.fromMap(row.getLocator());
        return new SearchHit(
                row.getId(),
                row.getDocumentId(),
                row.getVersionId(),
                row.getTitle(),
                row.getContent(),
                List.of(locator),
                channels,
                0.0,
                row.getOrdinal() != null ? row.getOrdinal() : 0,
                List.of(row.getId()),
                row.getKnowledgeBaseId());
    }
}
