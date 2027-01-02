package com.athena.knowledge.service;

import com.athena.config.properties.KnowledgeWorkerProperties;
import com.athena.graph.declarative.RagNodeContract;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.knowledge.client.RemoteRerankClient;
import com.athena.knowledge.client.RemoteRerankClient.RerankException;
import com.athena.knowledge.client.RemoteRerankClient.RerankItem;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.SearchHit;
import com.athena.knowledge.model.KnowledgeModels.SearchResult;
import com.athena.knowledge.pipeline.TextChunker;
import com.athena.knowledge.service.KnowledgeSearchService.RerankPackRequest;
import com.athena.knowledge.service.KnowledgeSearchService.RerankPackResult;
import com.athena.llm.client.TokenCounter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 知识库跨路 RRF 融合、重排、邻接合并与上下文预算裁剪协作者。
 */
final class KnowledgeRerankPacker {

    private static final double RRF_K = 60.0;
    private static final String CHANNEL_RERANK = "rerank";
    private static final String DEGRADED_RERANK_UNAVAILABLE = "rerank_unavailable";
    private static final Comparator<SearchHit> RANK_ORDER =
            Comparator.comparingDouble(SearchHit::rank)
                    .reversed()
                    .thenComparing(SearchHit::documentId)
                    .thenComparingInt(SearchHit::chunkOrdinal);

    private static final Logger log = LoggerFactory.getLogger(KnowledgeRerankPacker.class);

    private final RemoteRerankClient rerankClient;
    private final TokenCounter tokenCounter;

    KnowledgeRerankPacker(RemoteRerankClient rerankClient, TokenCounter tokenCounter) {
        this.rerankClient = rerankClient;
        this.tokenCounter = tokenCounter;
    }

    RerankPackResult rerankAndPack(RerankPackRequest request) {
        long started = System.nanoTime();
        String runId = currentRunId();
        String normalizedQuery = request.query() == null ? "" : request.query().trim();
        int effectiveTopK = Math.max(1, Math.min(request.topK(), RagNodeContract.MAX_TOP_K));
        int effectiveBudget =
                Math.max(
                        KnowledgeWorkerProperties.MIN_CONTEXT_BUDGET,
                        Math.min(
                                request.contextBudgetTokens(),
                                KnowledgeWorkerProperties.MAX_CONTEXT_BUDGET));

        int inputCount = 0;
        List<List<SearchHit>> safeLists =
                request.candidateLists() == null ? List.of() : request.candidateLists();
        for (List<SearchHit> list : safeLists) {
            if (list != null) {
                inputCount += list.size();
            }
        }
        List<SearchHit> fused = fuseByRrf(safeLists);
        Set<String> channels = new LinkedHashSet<>();
        if (request.priorChannels() != null) {
            channels.addAll(request.priorChannels());
        }
        Set<String> degraded = new LinkedHashSet<>();
        if (request.priorDegraded() != null) {
            degraded.addAll(request.priorDegraded());
        }

        List<String> channelList = new ArrayList<>(channels);
        List<String> stageDegraded = new ArrayList<>();
        List<SearchHit> reranked =
                request.rerankEnabled() && !normalizedQuery.isEmpty()
                        ? rerankOrFallback(
                                new RerankContext(
                                        normalizedQuery,
                                        fused,
                                        effectiveTopK,
                                        request.scoreThreshold(),
                                        runId),
                                channelList,
                                stageDegraded)
                        : fused;
        degraded.addAll(stageDegraded);
        boolean rerankApplied = channelList.contains(CHANNEL_RERANK);
        List<SearchHit> merged =
                request.mergeAdjacent() ? mergeAdjacentHits(reranked) : reranked;
        BudgetedHits budgeted =
                applyContextBudgetWithLimit(merged, effectiveBudget, effectiveTopK);
        List<SearchHit> finalHits = budgeted.hits();
        int totalTokens = budgeted.totalTokens();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        List<String> finalChannels = List.copyOf(new LinkedHashSet<>(channelList));
        List<String> finalDegraded = List.copyOf(degraded);
        List<String> finalStageDegraded = List.copyOf(new LinkedHashSet<>(stageDegraded));
        log.info(
                "knowledge_rerank_and_pack run_id={} input={} deduped={} output={}"
                        + " rerank_applied={} degraded={} total_tokens={} elapsed_ms={}",
                runId,
                inputCount,
                fused.size(),
                finalHits.size(),
                rerankApplied,
                finalDegraded,
                totalTokens,
                elapsedMs);
        return new RerankPackResult(
                finalHits,
                finalChannels,
                finalDegraded,
                finalStageDegraded,
                rerankApplied,
                inputCount,
                fused.size(),
                totalTokens,
                elapsedMs);
    }

    SearchResult finalizeHits(FinalizeHitsCommand command) {
        List<String> stageDegraded = new ArrayList<>();
        List<SearchHit> reranked =
                command.rerankEnabled()
                        ? rerankOrFallback(
                                new RerankContext(
                                        command.normalizedQuery(),
                                        command.ordered(),
                                        command.limit(),
                                        command.scoreThreshold(),
                                        currentRunId()),
                                command.channels(),
                                stageDegraded)
                        : command.ordered();
        command.degraded().addAll(stageDegraded);
        if (command.scoreThreshold() != null
                && Double.isFinite(command.scoreThreshold())
                && !command.channels().contains(CHANNEL_RERANK)) {
            reranked =
                    reranked.stream()
                            .filter(hit -> hit.rank() >= command.scoreThreshold())
                            .toList();
        }
        List<SearchHit> merged = mergeAdjacentHits(reranked);
        List<SearchHit> finalHits =
                applyContextBudgetWithLimit(merged, command.contextBudget(), command.limit())
                        .hits();
        return new SearchResult(
                finalHits,
                List.copyOf(command.channels()),
                List.copyOf(new LinkedHashSet<>(command.degraded())));
    }

    private static List<SearchHit> fuseByRrf(List<List<SearchHit>> candidateLists) {
        Map<String, SearchHit> bestHit = new LinkedHashMap<>();
        Map<String, Double> rrfScores = new LinkedHashMap<>();
        Map<String, Set<String>> mergedChannels = new LinkedHashMap<>();
        for (List<SearchHit> list : candidateLists) {
            if (list == null || list.isEmpty()) {
                continue;
            }
            for (int i = 0; i < list.size(); i++) {
                SearchHit hit = list.get(i);
                if (hit == null || hit.chunkId() == null || hit.chunkId().isBlank()) {
                    continue;
                }
                String chunkId = hit.chunkId();
                double contribution = 1.0 / (RRF_K + i + 1);
                rrfScores.merge(chunkId, contribution, Double::sum);
                mergedChannels
                        .computeIfAbsent(chunkId, k -> new LinkedHashSet<>())
                        .addAll(hit.channels() == null ? List.of() : hit.channels());
                bestHit.merge(
                        chunkId,
                        hit,
                        (existing, next) -> next.rank() > existing.rank() ? next : existing);
            }
        }
        List<SearchHit> fused = new ArrayList<>(bestHit.size());
        for (Map.Entry<String, SearchHit> entry : bestHit.entrySet()) {
            String chunkId = entry.getKey();
            SearchHit hit = entry.getValue();
            double score = rrfScores.getOrDefault(chunkId, hit.rank());
            List<String> chans = List.copyOf(mergedChannels.getOrDefault(chunkId, Set.of()));
            fused.add(hit.withRanking(score, chans));
        }
        fused.sort(RANK_ORDER);
        return fused;
    }

    private List<SearchHit> rerankOrFallback(
            RerankContext context, List<String> channels, List<String> stageDegraded) {
        if (!rerankClient.isConfigured() || context.hits().isEmpty()) {
            return context.hits();
        }
        int count =
                Math.min(
                        context.hits().size(),
                        Math.max(context.limit(), rerankClient.getCandidateLimit()));
        List<SearchHit> candidates = context.hits().subList(0, count);
        List<String> documents =
                candidates.stream()
                        .map(
                                hit ->
                                        TextChunker.buildIndexText(
                                                hit.text(), primaryLocator(hit), hit.title()))
                        .toList();
        long startNanos = System.nanoTime();
        try {
            List<RerankItem> results = rerankClient.rerank(context.query(), documents, count);
            Double minScore =
                    context.scoreThreshold() != null
                            ? context.scoreThreshold()
                            : rerankClient.getMinScore();
            List<SearchHit> reranked = filterRerankResults(candidates, results, minScore);
            channels.add(CHANNEL_RERANK);
            return reranked;
        } catch (Exception e) {
            String code =
                    e instanceof RerankException re ? re.getCode() : e.getClass().getSimpleName();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            if (e instanceof RerankException) {
                log.warn(
                        "knowledge_rerank_fallback run_id={} code={} candidates={} elapsed_ms={}",
                        context.runId(),
                        code,
                        count,
                        elapsedMs);
            } else {
                log.warn(
                        "knowledge_rerank_fallback run_id={} code={} candidates={} elapsed_ms={}",
                        context.runId(),
                        code,
                        count,
                        elapsedMs,
                        e);
            }
            stageDegraded.add(DEGRADED_RERANK_UNAVAILABLE);
            return context.hits();
        }
    }

    private static List<SearchHit> filterRerankResults(
            List<SearchHit> candidates, List<RerankItem> results, @Nullable Double minScore) {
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

    private BudgetedHits applyContextBudgetWithLimit(
            List<SearchHit> hits, int budget, int maxCount) {
        int remaining = budget;
        int totalTokens = 0;
        List<SearchHit> result = new ArrayList<>();
        for (SearchHit hit : hits) {
            if (result.size() >= maxCount) {
                break;
            }
            int tokens = TextChunker.countTokens(tokenCounter, hit.text());
            if (tokens <= remaining) {
                result.add(hit);
                remaining -= tokens;
                totalTokens += tokens;
                if (remaining == 0) {
                    break;
                }
            } else if (remaining > 0) {
                totalTokens += appendTruncatedHit(hit, remaining, result);
                break;
            } else {
                break;
            }
        }
        return new BudgetedHits(List.copyOf(result), totalTokens);
    }

    private int appendTruncatedHit(SearchHit hit, int remaining, List<SearchHit> result) {
        int prefixLen = TextChunker.largestTokenPrefix(tokenCounter, hit.text(), remaining);
        if (prefixLen > 0) {
            String truncatedText = hit.text().substring(0, prefixLen);
            result.add(
                    new SearchHit(
                            hit.chunkId(),
                            hit.documentId(),
                            hit.versionId(),
                            hit.title(),
                            truncatedText,
                            hit.locators(),
                            hit.channels(),
                            hit.rank(),
                            hit.chunkOrdinal(),
                            hit.chunkIds(),
                            hit.knowledgeBaseId()));
            return TextChunker.countTokens(tokenCounter, truncatedText);
        }
        return 0;
    }

    @Nullable
    private static ChunkLocator primaryLocator(SearchHit hit) {
        List<ChunkLocator> locators = hit.locators();
        return locators != null && !locators.isEmpty() ? locators.get(0) : null;
    }

    private static String currentRunId() {
        return ExecutionRuntimeScope.currentOptional()
                .map(ctx -> ctx.identity().runId())
                .filter(id -> id != null && !id.isBlank())
                .orElse("-");
    }

    record FinalizeHitsCommand(
            String normalizedQuery,
            List<SearchHit> ordered,
            int limit,
            int contextBudget,
            boolean rerankEnabled,
            @Nullable Double scoreThreshold,
            List<String> channels,
            List<String> degraded) {}

    private record BudgetedHits(List<SearchHit> hits, int totalTokens) {}

    private record RerankContext(
            String query,
            List<SearchHit> hits,
            int limit,
            @Nullable Double scoreThreshold,
            String runId) {}
}
