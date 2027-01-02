package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.rerank")
public record RerankProperties(
        String baseUrl,
        String apiKey,
        @DefaultValue("BAAI/bge-reranker-v2-m3") String model,
        @DefaultValue("32") int candidateLimit,
        @DefaultValue("0.82") Double minScore,
        @DefaultValue("SIGMOID") ScoreNormalization scoreNormalization,
        @DefaultValue("15.0") double timeoutSeconds,
        @DefaultValue("1") int maxRetries) {

    /**
     * 远程重排服务相关性分数归一化策略。
     */
    public enum ScoreNormalization {
        /** 直接使用上游返回的原始分数。 */
        NONE,
        /** 对原始 logit 分数应用 Sigmoid 映射至 (0, 1)。 */
        SIGMOID
    }

    public RerankProperties {
        if (model == null) {
            model = "BAAI/bge-reranker-v2-m3";
        }
        if (scoreNormalization == null) {
            scoreNormalization = ScoreNormalization.SIGMOID;
        }
    }

    public static RerankProperties defaults() {
        return new RerankProperties(
                null,
                null,
                "BAAI/bge-reranker-v2-m3",
                32,
                0.82,
                ScoreNormalization.SIGMOID,
                15.0,
                1);
    }
}
