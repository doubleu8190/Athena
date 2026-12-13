package com.athena.config.properties;

public class QdrantProperties {
    private String url = "http://127.0.0.1:6333";
    private String apiKey = "";
    private String collection = "athena_knowledge_development";
    private String memoryCollection = "athena_memories_development";
    private int timeoutSeconds = 30;

    public String getUrl() {
        return url;
    }

    public void setUrl(String value) {
        url = value;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String value) {
        apiKey = value;
    }

    public String getCollection() {
        return collection;
    }

    public void setCollection(String value) {
        collection = value;
    }

    public String getMemoryCollection() {
        return memoryCollection;
    }

    public void setMemoryCollection(String value) {
        memoryCollection = value;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(int value) {
        timeoutSeconds = value;
    }
}
