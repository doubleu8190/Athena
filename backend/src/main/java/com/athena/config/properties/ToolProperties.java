package com.athena.config.properties;

public class ToolProperties {
    private RetryProperties retry = new RetryProperties();
    private int historySearchDefaultLimit = 10;
    private int historySearchMaxLimit = 20;
    private int toolCallResultDefaultLength = 4000;
    private int toolCallResultMaxLength = 16000;

    public RetryProperties getRetry() {
        return retry;
    }

    public void setRetry(RetryProperties retry) {
        this.retry = retry;
    }

    public int getHistorySearchDefaultLimit() {
        return historySearchDefaultLimit;
    }

    public void setHistorySearchDefaultLimit(int historySearchDefaultLimit) {
        this.historySearchDefaultLimit = historySearchDefaultLimit;
    }

    public int getHistorySearchMaxLimit() {
        return historySearchMaxLimit;
    }

    public void setHistorySearchMaxLimit(int historySearchMaxLimit) {
        this.historySearchMaxLimit = historySearchMaxLimit;
    }

    public int getToolCallResultDefaultLength() {
        return toolCallResultDefaultLength;
    }

    public void setToolCallResultDefaultLength(int toolCallResultDefaultLength) {
        this.toolCallResultDefaultLength = toolCallResultDefaultLength;
    }

    public int getToolCallResultMaxLength() {
        return toolCallResultMaxLength;
    }

    public void setToolCallResultMaxLength(int toolCallResultMaxLength) {
        this.toolCallResultMaxLength = toolCallResultMaxLength;
    }

    public int effectiveHistorySearchMaxLimit() {
        return Math.max(1, historySearchMaxLimit);
    }

    public int effectiveHistorySearchDefaultLimit() {
        int max = effectiveHistorySearchMaxLimit();
        return Math.min(Math.max(1, historySearchDefaultLimit), max);
    }

    public int effectiveToolCallResultMaxLength() {
        return Math.max(1, toolCallResultMaxLength);
    }

    public int effectiveToolCallResultDefaultLength() {
        int max = effectiveToolCallResultMaxLength();
        return Math.min(Math.max(1, toolCallResultDefaultLength), max);
    }
}
