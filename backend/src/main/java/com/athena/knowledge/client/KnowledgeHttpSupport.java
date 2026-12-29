package com.athena.knowledge.client;

import com.athena.config.HttpClientConfig;
import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import okhttp3.Call;
import okhttp3.Callback;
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

    static HttpUrl parseEndpoint(String url, String invalidCode) {
        HttpUrl parsed = HttpUrl.parse(url);
        if (parsed == null) {
            throw new RemoteClientException(invalidCode, false);
        }
        return parsed;
    }

    static RequestBody jsonBody(Object payload, String serializeErrorCode) {
        try {
            byte[] bytes = JSON_MAPPER.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8);
            return RequestBody.create(bytes, HttpClientConfig.JSON_MEDIA_TYPE);
        } catch (IOException e) {
            throw new RemoteClientException(serializeErrorCode, false);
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
            boolean interruptedRetryable) {
        if (Thread.currentThread().isInterrupted()) {
            throw new RemoteClientException(errorPrefix + "_request_interrupted", interruptedRetryable);
        }
        OkHttpClient callClient = baseClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .readTimeout(Duration.ofMillis(readCallTimeoutMs))
                .callTimeout(Duration.ofMillis(readCallTimeoutMs))
                .build();
        // 使用异步 Call + 可中断等待，线程中断时立即调用 call.cancel()，避免同步 execute() 阻塞到 callTimeout
        Call call = callClient.newCall(request);
        CompletableFuture<String> future = new CompletableFuture<>();
        call.enqueue(new Callback() {
            @Override
            public void onFailure(Call failedCall, IOException e) {
                future.completeExceptionally(e);
            }

            @Override
            public void onResponse(Call completedCall, Response response) {
                try (Response closeable = response) {
                    int status = closeable.code();
                    if (status == 429 || status >= 500) {
                        future.completeExceptionally(
                                new RemoteClientException(errorPrefix + "_upstream_error", true));
                        return;
                    }
                    if (status < 200 || status >= 300) {
                        future.completeExceptionally(
                                new RemoteClientException(errorPrefix + "_upstream_rejected", false));
                        return;
                    }
                    ResponseBody responseBody = closeable.body();
                    future.complete(responseBody != null ? responseBody.string() : "");
                } catch (IOException | RuntimeException e) {
                    future.completeExceptionally(e);
                }
            }
        });
        try {
            return future.get();
        } catch (InterruptedException e) {
            call.cancel();
            Thread.currentThread().interrupt();
            throw new RemoteClientException(errorPrefix + "_request_interrupted", interruptedRetryable);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof IOException) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new RemoteClientException(errorPrefix + "_request_interrupted", interruptedRetryable);
                }
                throw new RemoteClientException(errorPrefix + "_upstream_unavailable", true);
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new RemoteClientException(errorPrefix + "_upstream_unavailable", true);
        }
    }

    static JsonNode readTree(String rawBody, String invalidJsonCode) {
        try {
            return JSON_MAPPER.readTree(rawBody);
        } catch (IOException e) {
            throw new RemoteClientException(invalidJsonCode, false);
        }
    }
}
