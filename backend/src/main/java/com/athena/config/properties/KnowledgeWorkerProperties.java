package com.athena.config.properties;

public class KnowledgeWorkerProperties {
    public static final int MIN_CONTEXT_BUDGET = 1;
    public static final int MAX_CONTEXT_BUDGET = 20_000;

    private boolean enabled = true;
    private double semanticMinScore = 0.35;
    private int defaultContextBudget = 4000;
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

    public int getDefaultContextBudget() {
        return defaultContextBudget;
    }

    public void setDefaultContextBudget(int defaultContextBudget) {
        if (defaultContextBudget < MIN_CONTEXT_BUDGET || defaultContextBudget > MAX_CONTEXT_BUDGET) {
            throw new IllegalArgumentException(
                    "defaultContextBudget must be between "
                            + MIN_CONTEXT_BUDGET
                            + " and "
                            + MAX_CONTEXT_BUDGET
                            + ", got: "
                            + defaultContextBudget);
        }
        this.defaultContextBudget = defaultContextBudget;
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
