package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.embedding")
public record EmbeddingProperties(
        String baseUrl,
        String apiKey,
        @DefaultValue("BAAI/bge-m3") String model,
        @DefaultValue("1024") int dimensions,
        @DefaultValue("true") boolean sendDimensions,
        @DefaultValue("30.0") double timeoutSeconds,
        @DefaultValue("32") int batchSize) {

    public EmbeddingProperties {
        if (model == null) {
            model = "BAAI/bge-m3";
        }
    }

    public static EmbeddingProperties defaults() {
        return new EmbeddingProperties(null, null, "BAAI/bge-m3", 1024, true, 30.0, 32);
    }
}
