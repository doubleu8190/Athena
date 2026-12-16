package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.rerank")
public record RerankProperties(
        String baseUrl,
        String apiKey,
        @DefaultValue("BAAI/bge-reranker-v2-m3") String model,
        @DefaultValue("32") int candidateLimit,
        @DefaultValue("0.2") Double minScore,
        @DefaultValue("15.0") double timeoutSeconds,
        @DefaultValue("1") int maxRetries) {

    public RerankProperties {
        if (model == null) {
            model = "BAAI/bge-reranker-v2-m3";
        }
    }

    public static RerankProperties defaults() {
        return new RerankProperties(null, null, "BAAI/bge-reranker-v2-m3", 32, 0.2, 15.0, 1);
    }
}
