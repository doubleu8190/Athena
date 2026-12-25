package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.qdrant")
public record QdrantProperties(
        @DefaultValue("http://127.0.0.1:6333") String url,
        @DefaultValue("") String apiKey,
        @DefaultValue("athena_knowledge_development") String collection,
        @DefaultValue("athena_memories_development") String memoryCollection,
        @DefaultValue("athena_graph_store_development") String graphStoreCollection,
        @DefaultValue("30") int timeoutSeconds) {

    public QdrantProperties {
        if (url == null) {
            url = "http://127.0.0.1:6333";
        }
        if (apiKey == null) {
            apiKey = "";
        }
        if (collection == null) {
            collection = "athena_knowledge_development";
        }
        if (memoryCollection == null) {
            memoryCollection = "athena_memories_development";
        }
        if (graphStoreCollection == null || graphStoreCollection.isBlank()) {
            graphStoreCollection = "athena_graph_store_development";
        }
    }

    public static QdrantProperties defaults() {
        return new QdrantProperties(
                "http://127.0.0.1:6333",
                "",
                "athena_knowledge_development",
                "athena_memories_development",
                "athena_graph_store_development",
                30);
    }
}
