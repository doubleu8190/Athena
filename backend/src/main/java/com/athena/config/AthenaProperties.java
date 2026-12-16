package com.athena.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.http.ResponseCookie;

@ConfigurationProperties(prefix = "athena")
public class AthenaProperties {

    private String env = "development";
    private boolean cookieSecure = false;
    private String sessionCookieName = "athena_session";
    private long sessionTtlSeconds = 7L * 24L * 60L * 60L;
    private long rememberSessionTtlSeconds = 30L * 24L * 60L * 60L;
    private long oauthStateTtlSeconds = 300L;
    private String publicOrigin;
    private boolean authMockEnabled = false;

    public boolean isProduction() {
        return "production".equalsIgnoreCase(env != null ? env.trim() : "");
    }

    public String getEnv() {
        return env;
    }

    public void setEnv(String env) {
        this.env = env;
    }

    public boolean isCookieSecure() {
        return cookieSecure;
    }

    public void setCookieSecure(boolean cookieSecure) {
        this.cookieSecure = cookieSecure;
    }

    public String getSessionCookieName() {
        return sessionCookieName;
    }

    public void setSessionCookieName(String sessionCookieName) {
        if (sessionCookieName != null && !sessionCookieName.isBlank()) {
            String normalized = sessionCookieName.trim();
            ResponseCookie.from(normalized, "").build();
            this.sessionCookieName = normalized;
        }
    }

    public long getSessionTtlSeconds() {
        return sessionTtlSeconds;
    }

    public void setSessionTtlSeconds(long sessionTtlSeconds) {
        this.sessionTtlSeconds = validatePositiveIntSeconds("sessionTtlSeconds", sessionTtlSeconds);
    }

    public long getRememberSessionTtlSeconds() {
        return rememberSessionTtlSeconds;
    }

    public void setRememberSessionTtlSeconds(long rememberSessionTtlSeconds) {
        this.rememberSessionTtlSeconds = validatePositiveIntSeconds("rememberSessionTtlSeconds",
                rememberSessionTtlSeconds);
    }

    public long getOauthStateTtlSeconds() {
        return oauthStateTtlSeconds;
    }

    public void setOauthStateTtlSeconds(long oauthStateTtlSeconds) {
        this.oauthStateTtlSeconds = validatePositiveIntSeconds("oauthStateTtlSeconds", oauthStateTtlSeconds);
    }

    private static long validatePositiveIntSeconds(String fieldName, long value) {
        if (value <= 0L || value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    fieldName + " must be between 1 and " + Integer.MAX_VALUE + ", got: " + value);
        }
        return value;
    }

    public String getPublicOrigin() {
        return publicOrigin;
    }

    public void setPublicOrigin(String publicOrigin) {
        this.publicOrigin = publicOrigin;
    }

    public boolean isAuthMockEnabled() {
        return authMockEnabled;
    }

    public void setAuthMockEnabled(boolean authMockEnabled) {
        this.authMockEnabled = authMockEnabled;
    }
}
