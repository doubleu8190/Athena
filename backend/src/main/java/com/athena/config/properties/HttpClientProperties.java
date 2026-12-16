package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.http-client")
public record HttpClientProperties(
        @DefaultValue("128") int maxRequests,
        @DefaultValue("64") int maxRequestsPerHost,
        @DefaultValue("64") int maxIdleConnections,
        @DefaultValue("5") long keepAliveDurationMinutes,
        @DefaultValue("15") long connectTimeoutSeconds,
        @DefaultValue("30") long writeTimeoutSeconds,
        @DefaultValue("60") long readTimeoutSeconds,
        @DefaultValue("true") boolean retryOnConnectionFailure) {

    public static HttpClientProperties defaults() {
        return new HttpClientProperties(128, 64, 64, 5L, 15L, 30L, 60L, true);
    }
}
