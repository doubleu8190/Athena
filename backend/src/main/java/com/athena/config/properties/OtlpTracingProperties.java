package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.lang.Nullable;

/**
 * OTLP HTTP Trace 导出器配置属性。
 */
@ConfigurationProperties(prefix = "athena.observability.otlp")
public record OtlpTracingProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("http://localhost:3000/api/public/otel/v1/traces") String endpoint,
        @Nullable String authorizationHeader,
        @DefaultValue("athena-backend") String serviceName,
        @DefaultValue("3000") int timeoutMs,
        @DefaultValue("64") int maxInFlightExports) {

    public static final String DEFAULT_ENDPOINT = "http://localhost:3000/api/public/otel/v1/traces";
    public static final String DEFAULT_SERVICE_NAME = "athena-backend";
    public static final int DEFAULT_TIMEOUT_MS = 3000;
    public static final int DEFAULT_MAX_IN_FLIGHT_EXPORTS = 64;

    public OtlpTracingProperties {
        if (endpoint == null || endpoint.isBlank()) {
            endpoint = DEFAULT_ENDPOINT;
        }
        if (serviceName == null || serviceName.isBlank()) {
            serviceName = DEFAULT_SERVICE_NAME;
        }
        if (timeoutMs <= 0) {
            timeoutMs = DEFAULT_TIMEOUT_MS;
        }
        if (maxInFlightExports <= 0) {
            maxInFlightExports = DEFAULT_MAX_IN_FLIGHT_EXPORTS;
        }
    }

    /**
     * 返回关闭导出且采用默认端点、服务名、超时与并发上限的 {@link OtlpTracingProperties} 实例。
     */
    public static OtlpTracingProperties defaults() {
        return new OtlpTracingProperties(
                false,
                DEFAULT_ENDPOINT,
                null,
                DEFAULT_SERVICE_NAME,
                DEFAULT_TIMEOUT_MS,
                DEFAULT_MAX_IN_FLIGHT_EXPORTS);
    }

    @Override
    public String toString() {
        String maskedAuth =
                authorizationHeader == null || authorizationHeader.isBlank()
                        ? "null"
                        : "[REDACTED]";
        return "OtlpTracingProperties["
                + "enabled="
                + enabled
                + ", endpoint="
                + endpoint
                + ", authorizationHeader="
                + maskedAuth
                + ", serviceName="
                + serviceName
                + ", timeoutMs="
                + timeoutMs
                + ", maxInFlightExports="
                + maxInFlightExports
                + "]";
    }
}
