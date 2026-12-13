package com.athena.config.properties;

public class OcrProperties {
    private String baseUrl;
    private String apiKey;
    private double timeoutSeconds = 120.0;
    private int maxPagesPerBatch = 20;
    private int minTextChars = 20;

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public double getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(double timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public int getMaxPagesPerBatch() {
        return maxPagesPerBatch;
    }

    public void setMaxPagesPerBatch(int maxPagesPerBatch) {
        this.maxPagesPerBatch = Math.max(1, maxPagesPerBatch);
    }

    public int getMinTextChars() {
        return minTextChars;
    }

    public void setMinTextChars(int minTextChars) {
        this.minTextChars = Math.max(0, minTextChars);
    }
}
