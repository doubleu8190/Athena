package com.athena.config.properties;

public class KnowledgeWorkerProperties {
    private boolean enabled = true;
    private double semanticMinScore = 0.35;
    private String ocrCacheRoot;
    private int ownerConcurrency = 2;
    private int workerConcurrency = 2;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public double getSemanticMinScore() {
        return semanticMinScore;
    }

    public void setSemanticMinScore(double semanticMinScore) {
        this.semanticMinScore = semanticMinScore;
    }

    public String getOcrCacheRoot() {
        return ocrCacheRoot;
    }

    public void setOcrCacheRoot(String ocrCacheRoot) {
        this.ocrCacheRoot = ocrCacheRoot;
    }

    public int getOwnerConcurrency() {
        return ownerConcurrency;
    }

    public void setOwnerConcurrency(int ownerConcurrency) {
        this.ownerConcurrency = ownerConcurrency;
    }

    public int getWorkerConcurrency() {
        return workerConcurrency;
    }

    public void setWorkerConcurrency(int workerConcurrency) {
        this.workerConcurrency = workerConcurrency;
    }
}
