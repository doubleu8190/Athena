package com.athena.config.properties;

public class McpProperties {
    private String secretKey;
    private int secretKeyVersion = 1;
    private String stdioBaseEnvNames;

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
}
