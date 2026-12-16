package com.athena.knowledge.client;

import com.athena.config.HttpClientConfig;
import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.BiFunction;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

public final class KnowledgeHttpSupport {

    static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private KnowledgeHttpSupport() {
    }

    public static class RemoteClientException extends RuntimeException {
        private final String code;
        private final boolean retryable;

        public RemoteClientException(String code, boolean retryable) {
            super(code);
            this.code = code;
            this.retryable = retryable;
        }

        public String getCode() {
            return code;
        }

        public boolean isRetryable() {
            return retryable;
        }
    }

    static OkHttpClient noRedirectClient(OkHttpClient base) {
        return base.newBuilder().followRedirects(false).followSslRedirects(false).build();
    }

    static HttpUrl parseEndpoint(String url, String invalidCode,
            BiFunction<String, Boolean, RuntimeException> errorFactory) {
        HttpUrl parsed = HttpUrl.parse(url);
        if (parsed == null) {
            throw errorFactory.apply(invalidCode, false);
        }
        return parsed;
    }

    static RequestBody jsonBody(Object payload, String serializeErrorCode,
            BiFunction<String, Boolean, RuntimeException> errorFactory) {
        try {
            byte[] bytes = JSON_MAPPER.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8);
            return RequestBody.create(bytes, HttpClientConfig.JSON_MEDIA_TYPE);
        } catch (IOException e) {
            throw errorFactory.apply(serializeErrorCode, false);
        }
    }

    static void addBearerAuth(Request.Builder builder, String apiKey) {
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("Authorization", "Bearer " + apiKey.trim());
        }
    }

    static String executeRequest(
            OkHttpClient baseClient,
            Request request,
            long connectTimeoutMs,
            long readCallTimeoutMs,
            String errorPrefix,
            boolean interruptedRetryable,
            BiFunction<String, Boolean, RuntimeException> errorFactory) {
        OkHttpClient callClient = baseClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .readTimeout(Duration.ofMillis(readCallTimeoutMs))
                .callTimeout(Duration.ofMillis(readCallTimeoutMs))
                .build();
        try (Response response = callClient.newCall(request).execute()) {
            int status = response.code();
            if (status == 429 || status >= 500) {
                throw errorFactory.apply(errorPrefix + "_upstream_error", true);
            }
            if (status < 200 || status >= 300) {
                throw errorFactory.apply(errorPrefix + "_upstream_rejected", false);
            }
            ResponseBody responseBody = response.body();
            return responseBody != null ? responseBody.string() : "";
        } catch (RuntimeException e) {
            throw e;
        } catch (IOException e) {
            if (Thread.currentThread().isInterrupted()) {
                throw errorFactory.apply(errorPrefix + "_request_interrupted", interruptedRetryable);
            }
            throw errorFactory.apply(errorPrefix + "_upstream_unavailable", true);
        }
    }

    static JsonNode readTree(String rawBody, String invalidJsonCode,
            BiFunction<String, Boolean, RuntimeException> errorFactory) {
        try {
            return JSON_MAPPER.readTree(rawBody);
        } catch (IOException e) {
            throw errorFactory.apply(invalidJsonCode, false);
        }
    }
}
