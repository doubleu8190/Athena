package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.workers.knowledge")
public record KnowledgeWorkerProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("0.35") double semanticMinScore,
        @DefaultValue("4000") int defaultContextBudget,
        String ocrCacheRoot,
        @DefaultValue("2") int ownerConcurrency,
        @DefaultValue("2") int workerConcurrency) {

    public static final int MIN_CONTEXT_BUDGET = 1;
    public static final int MAX_CONTEXT_BUDGET = 20_000;

    public KnowledgeWorkerProperties {
        if (defaultContextBudget < MIN_CONTEXT_BUDGET || defaultContextBudget > MAX_CONTEXT_BUDGET) {
            throw new IllegalArgumentException(
                    "defaultContextBudget must be between "
                            + MIN_CONTEXT_BUDGET
                            + " and "
                            + MAX_CONTEXT_BUDGET
                            + ", got: "
                            + defaultContextBudget);
        }
    }

    public static KnowledgeWorkerProperties defaults() {
        return new KnowledgeWorkerProperties(true, 0.35, 4000, null, 2, 2);
    }
}
