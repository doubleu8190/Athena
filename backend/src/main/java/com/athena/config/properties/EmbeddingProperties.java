package com.athena.config.properties;

public class EmbeddingProperties {
    private String baseUrl;
    private String apiKey;
    private String model = "BAAI/bge-m3";
    private int dimensions = 1024;
    private boolean sendDimensions = true;
    private double timeoutSeconds = 30.0;
    private int batchSize = 32;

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

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public int getDimensions() {
        return dimensions;
    }

    public void setDimensions(int dimensions) {
        this.dimensions = dimensions;
    }

    public boolean isSendDimensions() {
        return sendDimensions;
    }

    public void setSendDimensions(boolean sendDimensions) {
        this.sendDimensions = sendDimensions;
    }

    public double getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(double timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public int getBatchSize() {
        return batchSize;
    }

    public void setBatchSize(int batchSize) {
        this.batchSize = batchSize;
    }
}
