package com.athena.knowledge.service;

import com.athena.graph.declarative.RagNodeContract;
import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.lang.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 声明式 RAG 图直测与评测执行接口载荷模型。
 */
public final class RagGraphModels {

    public static final int MAX_USER_QUERY_LENGTH = 4000;
    public static final int MAX_KNOWLEDGE_BASE_IDS = 20;

    private RagGraphModels() {}

    /**
     * 声明式 RAG 图检索选项强类型模型。
     */
    public record RagRetrievalOptions(
            @JsonProperty("top_k")
                    @Nullable
                    @Min(value = RagNodeContract.MIN_TOP_K, message = "retrieval_options_invalid")
                    @Max(value = RagNodeContract.MAX_TOP_K, message = "retrieval_options_invalid")
                    Integer topK,
            @JsonProperty("rerank_enabled") @Nullable Boolean rerankEnabled,
            @JsonProperty("score_threshold") @Nullable Double scoreThreshold,
            @JsonProperty("context_budget_tokens")
                    @Nullable
                    @Min(
                            value = RagNodeContract.MIN_CONTEXT_BUDGET_TOKENS,
                            message = "retrieval_options_invalid")
                    @Max(
                            value = RagNodeContract.MAX_CONTEXT_BUDGET_TOKENS,
                            message = "retrieval_options_invalid")
                    Integer contextBudgetTokens) {

        /**
         * 判断是否未设置任何检索覆盖选项。
         */
        public boolean isEmpty() {
            return topK == null
                    && rerankEnabled == null
                    && scoreThreshold == null
                    && contextBudgetTokens == null;
        }

        /**
         * 将非空字段转换为图节点输入所需的键值映射。
         */
        public Map<String, Object> toOptionMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            if (topK != null) {
                map.put(RagNodeContract.OPT_TOP_K, topK);
            }
            if (rerankEnabled != null) {
                map.put(RagNodeContract.OPT_RERANK_ENABLED, rerankEnabled);
            }
            if (scoreThreshold != null) {
                map.put(RagNodeContract.OPT_SCORE_THRESHOLD, scoreThreshold);
            }
            if (contextBudgetTokens != null) {
                map.put(RagNodeContract.OPT_CONTEXT_BUDGET_TOKENS, contextBudgetTokens);
            }
            return map;
        }
    }

    /**
     * 声明式 RAG 图执行请求载荷。
     */
    public record RagExecuteRequest(
            @JsonProperty("graph_slug") @Nullable String graphSlug,
            @JsonProperty("graph_version_id") @Nullable String graphVersionId,
            @JsonProperty("user_query")
                    @NotBlank(message = "user_query_required")
                    @Size(max = MAX_USER_QUERY_LENGTH, message = "user_query_too_long")
                    String userQuery,
            @JsonProperty("knowledge_base_ids")
                    @Nullable
                    @Size(max = MAX_KNOWLEDGE_BASE_IDS, message = "knowledge_base_ids_too_many")
                    List<@NotBlank(message = "knowledge_base_id_blank") String> knowledgeBaseIds,
            @JsonProperty("project_id") @Nullable String projectId,
            @JsonProperty("model_profile_id") @Nullable String modelProfileId,
            @JsonProperty("retrieval_options") @Valid @Nullable RagRetrievalOptions retrievalOptions,
            @JsonProperty("include_raw_candidate_text") @Nullable Boolean includeRawCandidateText) {}

    /**
     * 声明式 RAG 图执行响应载荷。
     */
    public record RagExecuteResponse(
            @JsonProperty("run_id") String runId,
            @JsonProperty("trace_id") String traceId,
            @JsonProperty("graph_version_id") String graphVersionId,
            @JsonProperty("status") String status,
            @JsonProperty("corpus_fingerprint") String corpusFingerprint,
            @JsonProperty("final_output") @Nullable Object finalOutput,
            @JsonProperty("rag_trace") Map<String, Object> ragTrace) {}
}
