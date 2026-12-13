package com.athena.config.properties;

public class ToolProperties {
    private RetryProperties retry = new RetryProperties();

    public RetryProperties getRetry() {
        return retry;
    }

    public void setRetry(RetryProperties retry) {
        this.retry = retry;
    }
}
