package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 声明式 RAG 图执行与并行召回限流/超时/默认参数配置属性。
 */
@ConfigurationProperties(prefix = "athena.rag")
public record RagExecutionProperties(
        @DefaultValue("120") long executionTimeoutSeconds,
        @DefaultValue("16") int maxConcurrentExecutions,
        @DefaultValue("30") long recallTimeoutSeconds,
        @DefaultValue("64") int maxConcurrentRecallTasks,
        @DefaultValue("20") int defaultCandidateLimitPerQuery,
        @DefaultValue("4") int defaultParallelQueries,
        @DefaultValue("6") int defaultTopK,
        @DefaultValue("3000") int defaultContextBudgetTokens,
        @DefaultValue("10") int builtinSubagentMaxIterations,
        @DefaultValue("180") int builtinSubagentTimeoutSeconds,
        @DefaultValue("default") String defaultOrgId) {

    public static final long DEFAULT_EXECUTION_TIMEOUT_SECONDS = 120L;
    public static final int DEFAULT_MAX_CONCURRENT_EXECUTIONS = 16;
    public static final long DEFAULT_RECALL_TIMEOUT_SECONDS = 30L;
    public static final int DEFAULT_MAX_CONCURRENT_RECALL_TASKS = 64;
    public static final int DEFAULT_CANDIDATE_LIMIT_PER_QUERY = 20;
    public static final int DEFAULT_PARALLEL_QUERIES = 4;
    public static final int DEFAULT_TOP_K = 6;
    public static final int DEFAULT_CONTEXT_BUDGET_TOKENS = 3000;
    public static final int DEFAULT_BUILTIN_SUBAGENT_MAX_ITERATIONS = 10;
    public static final int DEFAULT_BUILTIN_SUBAGENT_TIMEOUT_SECONDS = 180;
    public static final String DEFAULT_ORG_ID = "default";

    public RagExecutionProperties {
        if (executionTimeoutSeconds <= 0L) {
            executionTimeoutSeconds = DEFAULT_EXECUTION_TIMEOUT_SECONDS;
        }
        if (maxConcurrentExecutions <= 0) {
            maxConcurrentExecutions = DEFAULT_MAX_CONCURRENT_EXECUTIONS;
        }
        if (recallTimeoutSeconds <= 0L) {
            recallTimeoutSeconds = DEFAULT_RECALL_TIMEOUT_SECONDS;
        }
        if (maxConcurrentRecallTasks <= 0) {
            maxConcurrentRecallTasks = DEFAULT_MAX_CONCURRENT_RECALL_TASKS;
        }
        if (defaultCandidateLimitPerQuery <= 0) {
            defaultCandidateLimitPerQuery = DEFAULT_CANDIDATE_LIMIT_PER_QUERY;
        }
        if (defaultParallelQueries <= 0) {
            defaultParallelQueries = DEFAULT_PARALLEL_QUERIES;
        }
        if (defaultTopK <= 0) {
            defaultTopK = DEFAULT_TOP_K;
        }
        if (defaultContextBudgetTokens <= 0) {
            defaultContextBudgetTokens = DEFAULT_CONTEXT_BUDGET_TOKENS;
        }
        if (builtinSubagentMaxIterations <= 0) {
            builtinSubagentMaxIterations = DEFAULT_BUILTIN_SUBAGENT_MAX_ITERATIONS;
        }
        if (builtinSubagentTimeoutSeconds <= 0) {
            builtinSubagentTimeoutSeconds = DEFAULT_BUILTIN_SUBAGENT_TIMEOUT_SECONDS;
        }
        if (defaultOrgId == null || defaultOrgId.isBlank()) {
            defaultOrgId = DEFAULT_ORG_ID;
        }
    }
}
