package com.athena.config.properties;

import com.athena.common.enums.SandboxMode;

// 默认 mode=local 仅用于本地开发运行受管技能脚本；sandbox_execute 仅在 mode=remote 且配置有效隔离网关时开放
public class SandboxProperties {
    private SandboxMode mode = SandboxMode.LOCAL;
    private String endpoint;
    private String authToken;
    private boolean toolEnabled = true;
    private boolean toolRequiresApproval = true;
    private int timeoutSeconds = 60;
    private int maxTimeoutSeconds = 180;
    private long maxInputTotalBytes = 30L * 1024 * 1024;
    private long maxArtifactBytes = 20L * 1024 * 1024;
    private long maxArtifactsTotalBytes = 50L * 1024 * 1024;
    private int maxArtifacts = 10;
    private int maxResponseBytes = 96 * 1024 * 1024;

    public SandboxMode getMode() {
        return mode;
    }

    public void setMode(SandboxMode mode) {
        this.mode = mode != null ? mode : SandboxMode.LOCAL;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public void setEndpoint(String endpoint) {
        this.endpoint = endpoint;
    }

    public String getAuthToken() {
        return authToken;
    }

    public void setAuthToken(String authToken) {
        this.authToken = authToken;
    }

    public boolean isToolEnabled() {
        return toolEnabled;
    }

    public void setToolEnabled(boolean toolEnabled) {
        this.toolEnabled = toolEnabled;
    }

    public boolean isToolRequiresApproval() {
        return toolRequiresApproval;
    }

    public void setToolRequiresApproval(boolean toolRequiresApproval) {
        this.toolRequiresApproval = toolRequiresApproval;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(int timeoutSeconds) {
        if (timeoutSeconds <= 0) {
            throw new IllegalArgumentException(
                    "athena.sandbox.timeout-seconds 必须为正整数，当前值: " + timeoutSeconds);
        }
        this.timeoutSeconds = timeoutSeconds;
    }

    public int getMaxTimeoutSeconds() {
        return maxTimeoutSeconds;
    }

    public void setMaxTimeoutSeconds(int maxTimeoutSeconds) {
        if (maxTimeoutSeconds <= 0) {
            throw new IllegalArgumentException(
                    "athena.sandbox.max-timeout-seconds 必须为正整数，当前值: " + maxTimeoutSeconds);
        }
        this.maxTimeoutSeconds = maxTimeoutSeconds;
    }

    public long getMaxInputTotalBytes() {
        return maxInputTotalBytes;
    }

    public void setMaxInputTotalBytes(long maxInputTotalBytes) {
        this.maxInputTotalBytes = maxInputTotalBytes;
    }

    public long getMaxArtifactBytes() {
        return maxArtifactBytes;
    }

    public void setMaxArtifactBytes(long maxArtifactBytes) {
        this.maxArtifactBytes = maxArtifactBytes;
    }

    public long getMaxArtifactsTotalBytes() {
        return maxArtifactsTotalBytes;
    }

    public void setMaxArtifactsTotalBytes(long maxArtifactsTotalBytes) {
        this.maxArtifactsTotalBytes = maxArtifactsTotalBytes;
    }

    public int getMaxArtifacts() {
        return maxArtifacts;
    }

    public void setMaxArtifacts(int maxArtifacts) {
        this.maxArtifacts = maxArtifacts;
    }

    public int getMaxResponseBytes() {
        return maxResponseBytes;
    }

    public void setMaxResponseBytes(int maxResponseBytes) {
        this.maxResponseBytes = maxResponseBytes;
    }
}
