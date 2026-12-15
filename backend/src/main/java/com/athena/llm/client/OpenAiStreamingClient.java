package com.athena.llm.client;

import com.athena.config.JacksonConfig;
import com.athena.config.properties.LlmProperties;
import com.athena.llm.client.OpenAiStreamSupport.StreamAccumulator;
import com.athena.llm.enums.ReasoningEffort;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.http.StreamResponse;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionChunk;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 基于官方 com.openai:openai-java SDK 的 OpenAI 兼容 Chat Completions 流式与非流式客户端。
 */
@Component
public class OpenAiStreamingClient {

    public static final int MAX_STREAM_CHUNKS = 65_536;
    public static final int MAX_TOOL_CALLS = 8;
    public static final int MAX_TOOL_ARGUMENT_BYTES = 64 * 1024;
    public static final int MAX_EVENT_BYTES = 1024 * 1024;
    public static final int MAX_ACCUMULATED_TEXT_CHARS = 2 * 1024 * 1024;

    private static final ScheduledExecutorService WATCHDOG_EXECUTOR = Executors.newScheduledThreadPool(
            2,
            r -> {
                Thread t = new Thread(r, "athena-llm-watchdog");
                t.setDaemon(true);
                return t;
            });

    private final OkHttpClient httpClient;
    private final Duration cancelPollInterval;

    @Autowired
    public OpenAiStreamingClient(OkHttpClient httpClient, LlmProperties llmProperties) {
        // 强制关闭自动重定向与 HTTPS 降级，避免外部传入未设防 client 时泄露 Authorization 与请求体
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null")
                .newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
        this.cancelPollInterval = (llmProperties != null ? llmProperties : new LlmProperties())
                .resolveCancelPollInterval();
    }

    public OpenAiStreamingClient(OkHttpClient httpClient) {
        this(httpClient, new LlmProperties());
    }

    public OpenAiStreamingClient(OkHttpClient httpClient, ObjectMapper objectMapper) {
        this(httpClient, new LlmProperties());
        Objects.requireNonNull(
                objectMapper != null ? objectMapper : JacksonConfig.sharedSnakeCaseMapper());
    }

    public Duration getCancelPollInterval() {
        return cancelPollInterval;
    }

    public record ChatMessage(
            String role,
            Object content,
            String toolCallId,
            List<Map<String, Object>> toolCalls) {

        public static ChatMessage ofText(String role, String text) {
            return new ChatMessage(role, text, null, null);
        }

        public static ChatMessage ofParts(String role, List<Map<String, Object>> parts) {
            return new ChatMessage(role, parts, null, null);
        }

        public static ChatMessage ofToolResult(String toolCallId, String content) {
            return new ChatMessage("tool", content, toolCallId, null);
        }
    }

    public record ResponseFormatJsonSchema(
            String name, Map<String, Object> schema, boolean strict) {
    }

    public record ChatCompletionRequest(
            List<ChatMessage> messages,
            List<Map<String, Object>> tools,
            String toolChoice,
            Integer maxTokens,
            Double temperature,
            Integer timeoutSeconds,
            Integer totalTimeoutSeconds,
            Double topP,
            ReasoningEffort reasoningEffort,
            Boolean parallelToolCalls,
            ResponseFormatJsonSchema responseFormat) {

        public ChatCompletionRequest(
                List<ChatMessage> messages,
                List<Map<String, Object>> tools,
                String toolChoice,
                Integer maxTokens,
                Double temperature,
                Integer timeoutSeconds,
                Integer totalTimeoutSeconds,
                Double topP,
                ReasoningEffort reasoningEffort,
                Boolean parallelToolCalls) {
            this(
                    messages,
                    tools,
                    toolChoice,
                    maxTokens,
                    temperature,
                    timeoutSeconds,
                    totalTimeoutSeconds,
                    topP,
                    reasoningEffort,
                    parallelToolCalls,
                    null);
        }

        public ChatCompletionRequest(
                List<ChatMessage> messages,
                List<Map<String, Object>> tools,
                String toolChoice,
                Integer maxTokens,
                Double temperature,
                Integer timeoutSeconds,
                Integer totalTimeoutSeconds,
                Double topP,
                ReasoningEffort reasoningEffort) {
            this(
                    messages,
                    tools,
                    toolChoice,
                    maxTokens,
                    temperature,
                    timeoutSeconds,
                    totalTimeoutSeconds,
                    topP,
                    reasoningEffort,
                    null,
                    null);
        }

        public ChatCompletionRequest(
                List<ChatMessage> messages,
                List<Map<String, Object>> tools,
                String toolChoice,
                Integer maxTokens,
                Double temperature,
                Integer timeoutSeconds,
                Integer totalTimeoutSeconds) {
            this(
                    messages,
                    tools,
                    toolChoice,
                    maxTokens,
                    temperature,
                    timeoutSeconds,
                    totalTimeoutSeconds,
                    null,
                    null,
                    null,
                    null);
        }

        public ChatCompletionRequest(
                List<ChatMessage> messages,
                List<Map<String, Object>> tools,
                String toolChoice,
                Integer maxTokens,
                Double temperature,
                Integer timeoutSeconds) {
            this(messages, tools, toolChoice, maxTokens, temperature, timeoutSeconds, null);
        }
    }

    public record UsageInfo(Integer inputTokens, Integer outputTokens, Integer totalTokens) {
        public boolean isComplete() {
            return inputTokens != null && outputTokens != null && totalTokens != null;
        }
    }

    public record MergedToolCall(String id, String name, String arguments) {
    }

    public record StreamResult(
            String content,
            String reasoningContent,
            List<MergedToolCall> toolCalls,
            String finishReason,
            UsageInfo usage) {
    }

    public record CompleteResult(String content, String finishReason, UsageInfo usage) {
    }

    public interface StreamListener {
        default void onContentDelta(String delta) {
        }

        default void onReasoningDelta(String delta) {
        }

        default void onToolCallDelta(
                int index, String callId, String nameDelta, String argumentsDelta) {
        }

        default void onCompleted(StreamResult result) {
        }
    }

    public static class LlmClientException extends RuntimeException {
        private final String errorCode;
        private final int statusCode;

        public LlmClientException(String errorCode, String message) {
            this(errorCode, 0, message, null);
        }

        public LlmClientException(
                String errorCode, int statusCode, String message, Throwable cause) {
            super(message, cause);
            this.errorCode = errorCode;
            this.statusCode = statusCode;
        }

        public String getErrorCode() {
            return errorCode;
        }

        public int getStatusCode() {
            return statusCode;
        }
    }

    /**
     * 发起非流式 Chat Completions 请求（用于上下文压缩与自动标题生成）。
     */
    public CompleteResult complete(RuntimeModelProfile runtime, ChatCompletionRequest request) {
        int timeoutSec = OpenAiStreamSupport.resolveCompleteTimeoutSeconds(runtime, request);
        OpenAIClient sdkClient = buildSdkClient(runtime, timeoutSec, timeoutSec, null, null, null);
        ChatCompletionCreateParams params = OpenAiStreamSupport.buildParams(runtime, request, false);

        try {
            ChatCompletion completion = sdkClient.chat().completions().create(params);
            if (completion.choices().isEmpty()) {
                throw new LlmClientException("llm_protocol_error", "Missing choices in response");
            }
            ChatCompletion.Choice first = completion.choices().get(0);
            String finishReason = first.finishReason().asString();
            String content = first.message().content().orElse("");
            UsageInfo usage = OpenAiStreamSupport.parseUsage(completion.usage().orElse(null));
            return new CompleteResult(content, finishReason, usage);
        } catch (LlmClientException e) {
            throw e;
        } catch (Exception e) {
            throw OpenAiStreamSupport.mapSdkException(e, false, false);
        }
    }

    /**
     * 发起流式 Chat Completions 请求（默认不启用外部取消轮询）。
     */
    public StreamResult stream(
            RuntimeModelProfile runtime, ChatCompletionRequest request, StreamListener listener) {
        return stream(runtime, request, listener, null, cancelPollInterval);
    }

    /**
     * 发起流式 Chat Completions 请求：分离块间空闲超时（readTimeout）与总超时（totalTimeout），
     * 并由后台调度线程定期轮询取消信号，命中取消或总超时时立刻终止连接并停止后续回调。
     */
    public StreamResult stream(
            RuntimeModelProfile modelProfile,
            ChatCompletionRequest request,
            StreamListener listener,
            BooleanSupplier cancellationCheck,
            Duration requestedCancelPollInterval) {
        validateStreamPreconditions(modelProfile, cancellationCheck);

        int totalTimeoutSec = OpenAiStreamSupport.resolveStreamTotalTimeoutSeconds(modelProfile, request);
        int readTimeoutSec = OpenAiStreamSupport.resolveStreamReadTimeoutSeconds(
                modelProfile, request, totalTimeoutSec);

        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean totalTimedOut = new AtomicBoolean(false);
        AtomicReference<Call> activeCallRef = new AtomicReference<>();
        AtomicReference<StreamResponse<ChatCompletionChunk>> activeStreamRef = new AtomicReference<>();
        OpenAIClient sdkClient = buildSdkClient(
                modelProfile,
                readTimeoutSec,
                totalTimeoutSec,
                activeCallRef,
                cancelled,
                totalTimedOut);
        ChatCompletionCreateParams params = OpenAiStreamSupport.buildParams(modelProfile, request, true);

        ScheduledFuture<?> totalTimeoutFuture = scheduleTotalTimeout(totalTimeoutSec, totalTimedOut, activeCallRef,
                activeStreamRef);
        ScheduledFuture<?> cancelFuture = scheduleCancellationWatch(
                cancellationCheck,
                requestedCancelPollInterval,
                cancelled,
                activeCallRef,
                activeStreamRef);
        try {
            return consumeStream(
                    sdkClient,
                    params,
                    listener,
                    cancellationCheck,
                    cancelled,
                    totalTimedOut,
                    activeStreamRef);
        } catch (LlmClientException e) {
            throw e;
        } catch (Exception e) {
            throw OpenAiStreamSupport.mapSdkException(e, cancelled.get(), totalTimedOut.get());
        } finally {
            cancelFutureSafely(cancelFuture);
            cancelFutureSafely(totalTimeoutFuture);
        }
    }

    private void validateStreamPreconditions(
            RuntimeModelProfile modelProfile, BooleanSupplier cancellationCheck) {
        if (!modelProfile.supportsStream()) {
            throw new LlmClientException(
                    "llm_capability_error", "Model profile does not support streaming");
        }
        if (cancellationCheck != null && cancellationCheck.getAsBoolean()) {
            throw new LlmClientException("llm_cancelled", "LLM stream cancelled");
        }
    }

    private ScheduledFuture<?> scheduleTotalTimeout(
            int totalTimeoutSec,
            AtomicBoolean totalTimedOut,
            AtomicReference<Call> activeCallRef,
            AtomicReference<StreamResponse<ChatCompletionChunk>> activeStreamRef) {
        return WATCHDOG_EXECUTOR.schedule(
                () -> {
                    totalTimedOut.set(true);
                    abortActiveStream(activeCallRef, activeStreamRef);
                },
                totalTimeoutSec,
                TimeUnit.SECONDS);
    }

    private ScheduledFuture<?> scheduleCancellationWatch(
            BooleanSupplier cancellationCheck,
            Duration requestedCancelPollInterval,
            AtomicBoolean cancelled,
            AtomicReference<Call> activeCallRef,
            AtomicReference<StreamResponse<ChatCompletionChunk>> activeStreamRef) {
        if (cancellationCheck == null) {
            return null;
        }
        Duration effectivePoll = requestedCancelPollInterval != null
                ? requestedCancelPollInterval
                : cancelPollInterval;
        long pollMs = Math.max(20L, effectivePoll.toMillis());
        return WATCHDOG_EXECUTOR.scheduleAtFixedRate(
                () -> {
                    if (!cancelled.get() && cancellationCheck.getAsBoolean()) {
                        cancelled.set(true);
                        abortActiveStream(activeCallRef, activeStreamRef);
                    }
                },
                pollMs,
                pollMs,
                TimeUnit.MILLISECONDS);
    }

    private StreamResult consumeStream(
            OpenAIClient sdkClient,
            ChatCompletionCreateParams params,
            StreamListener listener,
            BooleanSupplier cancellationCheck,
            AtomicBoolean cancelled,
            AtomicBoolean totalTimedOut,
            AtomicReference<StreamResponse<ChatCompletionChunk>> activeStreamRef) {
        StreamAccumulator accumulator = new StreamAccumulator(listener);
        try (StreamResponse<ChatCompletionChunk> streamResponse = sdkClient.chat().completions()
                .createStreaming(params)) {
            activeStreamRef.set(streamResponse);
            checkAbortState(cancellationCheck, cancelled, totalTimedOut);
            Iterator<ChatCompletionChunk> it = streamResponse.stream().iterator();
            while (it.hasNext()) {
                checkAbortState(cancellationCheck, cancelled, totalTimedOut);
                accumulator.acceptChunk(it.next());
            }
            checkFinalAbortState(cancelled, totalTimedOut);
            return accumulator.toResult();
        }
    }

    private static void checkAbortState(
            BooleanSupplier cancellationCheck,
            AtomicBoolean cancelled,
            AtomicBoolean totalTimedOut) {
        if (cancelled.get() || (cancellationCheck != null && cancellationCheck.getAsBoolean())) {
            cancelled.set(true);
            throw new LlmClientException("llm_cancelled", "LLM stream cancelled");
        }
        if (totalTimedOut.get()) {
            throw new LlmClientException("llm_timeout", "LLM stream total timeout");
        }
    }

    private static void checkFinalAbortState(
            AtomicBoolean cancelled, AtomicBoolean totalTimedOut) {
        if (cancelled.get()) {
            throw new LlmClientException("llm_cancelled", "LLM stream cancelled");
        }
        if (totalTimedOut.get()) {
            throw new LlmClientException("llm_timeout", "LLM stream total timeout");
        }
    }

    private OpenAIClient buildSdkClient(
            RuntimeModelProfile runtime,
            int readTimeoutSec,
            int totalTimeoutSec,
            AtomicReference<Call> activeCallRef,
            AtomicBoolean cancelled,
            AtomicBoolean totalTimedOut) {
        String baseUrl = OpenAiStreamSupport.normalizeBaseUrl(runtime.baseUrl());
        OkHttpClient.Builder clientBuilder = httpClient
                .newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(15, readTimeoutSec)))
                .readTimeout(Duration.ofSeconds(readTimeoutSec))
                .callTimeout(Duration.ofSeconds(totalTimeoutSec))
                .followRedirects(false)
                .followSslRedirects(false);
        if (activeCallRef != null) {
            clientBuilder.addInterceptor(
                    chain -> {
                        Call call = chain.call();
                        activeCallRef.set(call);
                        if ((cancelled != null && cancelled.get())
                                || (totalTimedOut != null && totalTimedOut.get())) {
                            call.cancel();
                        }
                        return chain.proceed(chain.request());
                    });
        }
        return OpenAIOkHttpClient.builder()
                .okHttpClient(clientBuilder.build())
                .baseUrl(baseUrl)
                .apiKey(runtime.apiKey() != null ? runtime.apiKey() : "")
                .maxRetries(0)
                .build();
    }

    private static void abortActiveStream(
            AtomicReference<Call> activeCallRef,
            AtomicReference<StreamResponse<ChatCompletionChunk>> activeStreamRef) {
        Call call = activeCallRef.get();
        if (call != null) {
            call.cancel();
        }
        closeQuietly(activeStreamRef.get());
    }

    private static void cancelFutureSafely(ScheduledFuture<?> future) {
        if (future != null) {
            future.cancel(false);
        }
    }

    private static void closeQuietly(StreamResponse<?> streamResponse) {
        if (streamResponse == null) {
            return;
        }
        try {
            streamResponse.close();
        } catch (Exception ignored) {
        }
    }
}
