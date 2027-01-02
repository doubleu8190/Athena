package com.athena.graph.declarative;

/**
 * 声明式 RAG 检索与重排节点共享的通道名、载荷键名与参数范围契约。
 */
public final class RagNodeContract {

    public static final String NODE_TYPE_LLM = "llm_node";
    public static final String NODE_TYPE_BRANCH_ROUTER = "branch_router_node";
    public static final String NODE_TYPE_KNOWLEDGE_RETRIEVE = "knowledge_retrieve_node";
    public static final String NODE_TYPE_KNOWLEDGE_RERANK = "knowledge_rerank_node";

    public static final String SUFFICIENCY_SUFFICIENT = "SUFFICIENT";
    public static final String SUFFICIENCY_PARTIAL = "PARTIAL";
    public static final String SUFFICIENCY_INSUFFICIENT = "INSUFFICIENT";
    public static final String PAYLOAD_SUFFICIENCY_KEY = "sufficiency";

    public static final String CFG_QUERIES_EXPR = "queries_expr";
    public static final String CFG_BASE_IDS_EXPR = "base_ids_expr";
    public static final String CFG_CANDIDATE_LIMIT_PER_QUERY = "candidate_limit_per_query";
    public static final String CFG_MAX_PARALLEL_QUERIES = "max_parallel_queries";
    public static final String CFG_OUTPUT_CHANNEL = "output_channel";
    public static final String CFG_INCREMENT_CHANNEL = "increment_channel";
    public static final String CFG_QUERY_EXPR = "query_expr";
    public static final String CFG_CANDIDATES_CHANNEL = "candidates_channel";
    public static final String CFG_MERGE_ADJACENT = "merge_adjacent";
    public static final String CFG_HISTORY_CHANNEL = "history_channel";

    public static final String CHANNEL_USER_QUERY = "user_query";
    public static final String CHANNEL_USER_TEXT = "user_text";
    public static final String CHANNEL_REWRITTEN_QUERIES = "rewritten_queries";
    public static final String CHANNEL_RAW_CANDIDATES = "raw_candidates";
    public static final String CHANNEL_RERANKED_EVIDENCE = "reranked_evidence";
    public static final String CHANNEL_RERANK_HISTORY = "rerank_history";
    public static final String CHANNEL_EVIDENCE_ASSESSMENT = "evidence_assessment";
    public static final String CHANNEL_RETRY_COUNT = "retry_count";
    public static final String CHANNEL_FINAL_ANSWER = "final_answer";

    public static final String INPUT_OWNER_ID_KEY = "owner_id";
    public static final String INPUT_PROJECT_ID_KEY = "project_id";
    public static final String INPUT_KNOWLEDGE_BASE_IDS_KEY = "knowledge_base_ids";
    public static final String RETRIEVAL_OPTIONS_KEY = "retrieval_options";

    public static final String OPT_TOP_K = "top_k";
    public static final String OPT_RERANK_ENABLED = "rerank_enabled";
    public static final String OPT_SCORE_THRESHOLD = "score_threshold";
    public static final String OPT_CONTEXT_BUDGET_TOKENS = "context_budget_tokens";

    public static final String PAYLOAD_ROUND_KEY = "round";
    public static final String PAYLOAD_SEARCHED_BASE_IDS_KEY = "searched_base_ids";
    public static final String PAYLOAD_QUERY_RESULTS_KEY = "query_results";
    public static final String PAYLOAD_QUERY_KEY = "query";
    public static final String PAYLOAD_DEGRADED_REASONS_KEY = "degraded_reasons";
    public static final String PAYLOAD_UNRECOVERABLE_KEY = "unrecoverable";
    public static final String PAYLOAD_HITS_KEY = "hits";
    public static final String PAYLOAD_ITEMS_KEY = "items";
    public static final String PAYLOAD_CHANNELS_KEY = "channels";
    public static final String PAYLOAD_TEXT_KEY = "text";
    public static final String PAYLOAD_LATENCY_MS_KEY = "latency_ms";
    public static final String PAYLOAD_CHUNK_ID_KEY = "chunk_id";
    public static final String PAYLOAD_CHUNK_IDS_KEY = "chunk_ids";
    public static final String PAYLOAD_DOCUMENT_ID_KEY = "document_id";
    public static final String PAYLOAD_VERSION_ID_KEY = "version_id";
    public static final String PAYLOAD_KNOWLEDGE_BASE_ID_KEY = "knowledge_base_id";
    public static final String PAYLOAD_CHUNK_ORDINAL_KEY = "chunk_ordinal";
    public static final String PAYLOAD_TITLE_KEY = "title";
    public static final String PAYLOAD_LOCATORS_KEY = "locators";
    public static final String PAYLOAD_RETRIEVAL_SCORE_KEY = "retrieval_score";
    public static final String PAYLOAD_RERANK_SCORE_KEY = "rerank_score";
    public static final String PAYLOAD_RERANK_APPLIED_KEY = "rerank_applied";
    public static final String PAYLOAD_INPUT_CANDIDATE_COUNT_KEY = "input_candidate_count";
    public static final String PAYLOAD_DEDUPED_COUNT_KEY = "deduped_count";
    public static final String PAYLOAD_OUTPUT_COUNT_KEY = "output_count";
    public static final String PAYLOAD_TOTAL_TOKENS_KEY = "total_tokens";
    public static final String PAYLOAD_CITATION_INDEX_KEY = "citation_index";

    public static final int MIN_CANDIDATE_LIMIT_PER_QUERY = 1;
    public static final int MAX_CANDIDATE_LIMIT_PER_QUERY = 40;

    public static final int MIN_PARALLEL_QUERIES = 1;
    public static final int MAX_PARALLEL_QUERIES = 8;

    public static final int MIN_TOP_K = 1;
    public static final int MAX_TOP_K = 20;

    public static final int MIN_CONTEXT_BUDGET_TOKENS = 100;
    public static final int MAX_CONTEXT_BUDGET_TOKENS = 16000;

    private RagNodeContract() {}
}
