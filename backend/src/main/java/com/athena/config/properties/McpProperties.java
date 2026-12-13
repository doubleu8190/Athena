package com.athena.config.properties;

public class McpProperties {
    private String secretKey;
    private int secretKeyVersion = 1;
    private String stdioBaseEnvNames;
    private int deadlineSeconds = 30;
    // 仅作用于 Streamable HTTP 响应体上限；Stdio 子进程传输不适用该限制
    private int maxResponseBytes = 2 * 1024 * 1024;

    public String getSecretKey() {
        return secretKey;
    }

    public void setSecretKey(String secretKey) {
        this.secretKey = secretKey;
    }

    public int getSecretKeyVersion() {
        return secretKeyVersion;
    }

    public void setSecretKeyVersion(int secretKeyVersion) {
        this.secretKeyVersion = secretKeyVersion;
    }

    public String getStdioBaseEnvNames() {
        return stdioBaseEnvNames;
    }

    public void setStdioBaseEnvNames(String stdioBaseEnvNames) {
        this.stdioBaseEnvNames = stdioBaseEnvNames;
    }

    public int getDeadlineSeconds() {
        return deadlineSeconds;
    }

    public void setDeadlineSeconds(int deadlineSeconds) {
        this.deadlineSeconds = deadlineSeconds;
    }

    public int getMaxResponseBytes() {
        return maxResponseBytes;
    }

    public void setMaxResponseBytes(int maxResponseBytes) {
        this.maxResponseBytes = maxResponseBytes;
    }
}
