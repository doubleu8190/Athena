package com.athena.llm.client;

import com.athena.config.HttpClientConfig;
import com.athena.config.properties.LlmProperties;
import com.athena.llm.enums.ReasoningEffort;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.JsonNumber;
import com.openai.core.JsonObject;
import com.openai.core.JsonString;
import com.openai.core.JsonValue;
import com.openai.core.http.StreamResponse;
import com.openai.errors.OpenAIServiceException;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionAssistantMessageParam;
import com.openai.models.chat.completions.ChatCompletionChunk;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionMessageParam;
import com.openai.models.chat.completions.ChatCompletionStreamOptions;
import com.openai.models.chat.completions.ChatCompletionSystemMessageParam;
import com.openai.models.chat.completions.ChatCompletionToolMessageParam;
import com.openai.models.chat.completions.ChatCompletionUserMessageParam;
import com.openai.models.completions.CompletionUsage;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 基于官方 com.openai:openai-java SDK 的 OpenAI 兼容 Chat Completions 流式与非流式客户端。
 */
@Component
public class OpenAiStreamingClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiStreamingClient.class);

    public static final int MAX_STREAM_CHUNKS = 65_536;
    public static final int MAX_TOOL_CALLS = 8;
    public static final int MAX_TOOL_ARGUMENT_BYTES = 64 * 1024;
    public static final int MAX_ACCUMULATED_TEXT_CHARS = 2 * 1024 * 1024;

    private static final ScheduledExecutorService WATCHDOG_EXECUTOR = Executors.newScheduledThreadPool(
            2,
            r -> {
                Thread t = new Thread(r, "athena-llm-watchdog");
                t.setDaemon(true);
                return t;
            });
    private static final ExecutorService WATCH_TASK_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final OkHttpClient httpClient;
    private final Duration cancelPollInterval;
    private final int defaultMaxConcurrentPerModel;
    private final int defaultMaxRpmPerModel;
    private final LlmRateLimiter rateLimiter;

    public OpenAiStreamingClient(OkHttpClient httpClient, LlmProperties llmProperties) {
        this(
                httpClient,
                llmProperties,
                new LlmRateLimiter(llmProperties != null ? llmProperties : LlmProperties.defaults()));
    }

    @Autowired
    public OpenAiStreamingClient(
            OkHttpClient httpClient, LlmProperties llmProperties, LlmRateLimiter rateLimiter) {
        // 强制关闭自动重定向与 HTTPS 降级，避免外部传入未设防 client 时泄露 Authorization 与请求体
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null")
                .newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
        LlmProperties effective = llmProperties != null ? llmProperties : LlmProperties.defaults();
        this.cancelPollInterval = effective.resolveCancelPollInterval();
        this.defaultMaxConcurrentPerModel = effective.maxConcurrentPerModel();
        this.defaultMaxRpmPerModel = effective.maxRpmPerModel();
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter must not be null");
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
            ResponseFormatJsonSchema responseFormat,
            String promptCacheKey) {

        public ChatCompletionRequest(
                List<ChatMessage> messages,
                List<Map<String, Object>> tools,
                String toolChoice,
                Integer maxTokens,
                Double temperature,
                Integer timeoutSeconds,
                Integer totalTimeoutSeconds) {
            this(
                    messages, tools, toolChoice, maxTokens, temperature,
                    timeoutSeconds, totalTimeoutSeconds, null, null, null, null, null);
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
                ReasoningEffort reasoningEffort,
                Boolean parallelToolCalls,
                ResponseFormatJsonSchema responseFormat) {
            this(
                    messages, tools, toolChoice, maxTokens, temperature,
                    timeoutSeconds, totalTimeoutSeconds, topP, reasoningEffort, parallelToolCalls, responseFormat,
                    null);
        }
    }

    public record UsageInfo(
            Integer inputTokens,
            Integer outputTokens,
            Integer totalTokens,
            Integer cachedInputTokens) {

        public UsageInfo(Integer inputTokens, Integer outputTokens, Integer totalTokens) {
            this(inputTokens, outputTokens, totalTokens, null);
        }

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
        int timeoutSec = resolveCompleteTimeoutSeconds(runtime, request);
        try (LlmRateLimiter.Permit ignored = rateLimiter.acquire(buildAcquireRequest(runtime, true, null))) {
            OpenAIClient sdkClient = buildSdkClient(runtime, timeoutSec, timeoutSec, null, null, null);
            ChatCompletionCreateParams params = buildParams(runtime, request, false);
            ChatCompletion completion = sdkClient.chat().completions().create(params);
            if (completion.choices().isEmpty()) {
                throw new LlmClientException("llm_protocol_error", "Missing choices in response");
            }
            ChatCompletion.Choice first = completion.choices().get(0);
            String finishReason = first.finishReason().asString();
            String content = first.message().content().orElse("");
            UsageInfo usage = parseUsage(completion.usage().orElse(null));
            return new CompleteResult(content, finishReason, usage);
        } catch (LlmClientException e) {
            throw e;
        } catch (Exception e) {
            throw mapSdkException(e, false, false);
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

        int totalTimeoutSec = resolveStreamTotalTimeoutSeconds(modelProfile, request);
        int readTimeoutSec = resolveStreamReadTimeoutSeconds(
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
        ChatCompletionCreateParams params = buildParams(modelProfile, request, true);

        ScheduledFuture<?> totalTimeoutFuture = null;
        ScheduledFuture<?> cancelFuture = scheduleCancellationWatch(
                cancellationCheck,
                requestedCancelPollInterval,
                cancelled,
                activeCallRef,
                activeStreamRef);
        try (LlmRateLimiter.Permit ignored = rateLimiter.acquire(
                buildAcquireRequest(modelProfile, false, cancellationCheck))) {
            totalTimeoutFuture = scheduleTotalTimeout(totalTimeoutSec, totalTimedOut, activeCallRef,
                    activeStreamRef);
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
            throw mapSdkException(e, cancelled.get(), totalTimedOut.get());
        } finally {
            cancelFutureSafely(cancelFuture);
            cancelFutureSafely(totalTimeoutFuture);
        }
    }

    LlmRateLimiter.AcquireRequest buildAcquireRequest(
            RuntimeModelProfile profile, boolean background, BooleanSupplier cancellationCheck) {
        String bucketKey = LlmRateLimiter.profileBucketKey(
                profile.id(), normalizeBaseUrl(profile.baseUrl()), profile.model());
        int maxConcurrency = profile.maxConcurrency() > 0
                ? profile.maxConcurrency()
                : defaultMaxConcurrentPerModel;
        int maxRpm = profile.maxRpm() != null ? profile.maxRpm() : defaultMaxRpmPerModel;
        return new LlmRateLimiter.AcquireRequest(
                bucketKey, maxConcurrency, maxRpm, background, cancellationCheck);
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

    static ScheduledFuture<?> scheduleTotalTimeout(
            int totalTimeoutSec,
            AtomicBoolean totalTimedOut,
            AtomicReference<Call> activeCallRef,
            AtomicReference<StreamResponse<ChatCompletionChunk>> activeStreamRef) {
        return scheduleTotalTimeoutMillis(
                TimeUnit.SECONDS.toMillis(Math.max(1, totalTimeoutSec)),
                totalTimedOut,
                activeCallRef,
                activeStreamRef);
    }

    static ScheduledFuture<?> scheduleTotalTimeoutMillis(
            long totalTimeoutMillis,
            AtomicBoolean totalTimedOut,
            AtomicReference<Call> activeCallRef,
            AtomicReference<StreamResponse<ChatCompletionChunk>> activeStreamRef) {
        return WATCHDOG_EXECUTOR.schedule(
                () -> {
                    totalTimedOut.set(true);
                    WATCH_TASK_EXECUTOR.execute(() -> abortActiveStream(activeCallRef, activeStreamRef));
                },
                Math.max(1L, totalTimeoutMillis),
                TimeUnit.MILLISECONDS);
    }

    static ScheduledFuture<?> scheduleCancellationWatch(
            BooleanSupplier cancellationCheck,
            Duration requestedCancelPollInterval,
            Duration defaultCancelPollInterval,
            AtomicBoolean cancelled,
            AtomicReference<Call> activeCallRef,
            AtomicReference<StreamResponse<ChatCompletionChunk>> activeStreamRef) {
        if (cancellationCheck == null) {
            return null;
        }
        Duration effectivePoll = requestedCancelPollInterval != null
                ? requestedCancelPollInterval
                : defaultCancelPollInterval;
        long pollMs = Math.max(20L, effectivePoll.toMillis());
        AtomicBoolean checkInFlight = new AtomicBoolean(false);
        return WATCHDOG_EXECUTOR.scheduleAtFixedRate(
                () -> {
                    if (cancelled.get() || !checkInFlight.compareAndSet(false, true)) {
                        return;
                    }
                    WATCH_TASK_EXECUTOR.execute(() -> {
                        try {
                            if (!cancelled.get() && cancellationCheck.getAsBoolean()) {
                                cancelled.set(true);
                                abortActiveStream(activeCallRef, activeStreamRef);
                            }
                        } catch (Exception e) {
                            log.warn("LLM stream cancellation check failed: err={}", e.getMessage());
                        } finally {
                            checkInFlight.set(false);
                        }
                    });
                },
                pollMs,
                pollMs,
                TimeUnit.MILLISECONDS);
    }

    private ScheduledFuture<?> scheduleCancellationWatch(
            BooleanSupplier cancellationCheck,
            Duration requestedCancelPollInterval,
            AtomicBoolean cancelled,
            AtomicReference<Call> activeCallRef,
            AtomicReference<StreamResponse<ChatCompletionChunk>> activeStreamRef) {
        return scheduleCancellationWatch(
                cancellationCheck,
                requestedCancelPollInterval,
                cancelPollInterval,
                cancelled,
                activeCallRef,
                activeStreamRef);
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
            checkAbortState(null, cancelled, totalTimedOut);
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

    private OpenAIClient buildSdkClient(
            RuntimeModelProfile runtime,
            int readTimeoutSec,
            int totalTimeoutSec,
            AtomicReference<Call> activeCallRef,
            AtomicBoolean cancelled,
            AtomicBoolean totalTimedOut) {
        String baseUrl = normalizeBaseUrl(runtime.baseUrl());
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

    static ChatCompletionCreateParams buildParams(
            RuntimeModelProfile runtime, ChatCompletionRequest req, boolean stream) {
        ChatCompletionCreateParams.Builder b = ChatCompletionCreateParams.builder().model(runtime.model());
        applySamplingOptions(b, runtime, req);
        applyStreamAndToolOptions(b, req, stream);
        if (req.messages() != null) {
            for (ChatMessage msg : req.messages()) {
                b.addMessage(toSdkMessage(msg));
            }
        }
        return b.build();
    }

    private static void applySamplingOptions(
            ChatCompletionCreateParams.Builder b,
            RuntimeModelProfile runtime,
            ChatCompletionRequest req) {
        if (req.maxTokens() != null && req.maxTokens() > 0) {
            b.maxCompletionTokens(req.maxTokens().longValue());
        } else if (runtime.maxOutputTokens() > 0) {
            b.maxCompletionTokens((long) runtime.maxOutputTokens());
        }
        if (req.temperature() != null) {
            b.temperature(req.temperature());
        } else if (runtime.temperature() != null) {
            b.temperature(runtime.temperature());
        }
        if (req.topP() != null) {
            b.topP(req.topP());
        }
        if (req.reasoningEffort() != null) {
            b.putAdditionalBodyProperty(
                    "reasoning_effort", JsonValue.from(req.reasoningEffort().value()));
        }
    }

    private static void applyStreamAndToolOptions(
            ChatCompletionCreateParams.Builder b, ChatCompletionRequest req, boolean stream) {
        if (stream) {
            b.streamOptions(ChatCompletionStreamOptions.builder().includeUsage(true).build());
        }
        if (req.tools() != null && !req.tools().isEmpty()) {
            b.putAdditionalBodyProperty("tools", JsonValue.from(req.tools()));
            if (Boolean.TRUE.equals(req.parallelToolCalls())) {
                b.putAdditionalBodyProperty("parallel_tool_calls", JsonValue.from(true));
            }
        }
        if (req.toolChoice() != null && !req.toolChoice().isBlank()) {
            b.putAdditionalBodyProperty("tool_choice", JsonValue.from(req.toolChoice()));
        }
        if (req.promptCacheKey() != null && !req.promptCacheKey().isBlank()) {
            b.putAdditionalBodyProperty("prompt_cache_key", JsonValue.from(req.promptCacheKey().strip()));
        }
        ResponseFormatJsonSchema rf = req.responseFormat();
        if (rf != null) {
            b.putAdditionalBodyProperty(
                    "response_format",
                    JsonValue.from(
                            Map.of(
                                    "type",
                                    "json_schema",
                                    "json_schema",
                                    Map.of(
                                            "name", rf.name(),
                                            "strict", rf.strict(),
                                            "schema", rf.schema()))));
        }
    }

    static ChatCompletionMessageParam toSdkMessage(ChatMessage msg) {
        String role = msg.role() != null ? msg.role() : "user";
        return switch (role) {
            case "system" ->
                ChatCompletionMessageParam.ofSystem(
                        ChatCompletionSystemMessageParam.builder()
                                .content(textOrEmpty(msg.content()))
                                .build());
            case "assistant" -> buildAssistantMessage(msg);
            case "tool" ->
                ChatCompletionMessageParam.ofTool(
                        ChatCompletionToolMessageParam.builder()
                                .toolCallId(msg.toolCallId() != null ? msg.toolCallId() : "")
                                .content(textOrEmpty(msg.content()))
                                .build());
            default -> buildUserMessage(msg);
        };
    }

    private static ChatCompletionMessageParam buildAssistantMessage(ChatMessage msg) {
        ChatCompletionAssistantMessageParam.Builder ab = ChatCompletionAssistantMessageParam.builder();
        if (msg.content() != null) {
            ab.content(String.valueOf(msg.content()));
        }
        if (msg.toolCalls() != null && !msg.toolCalls().isEmpty()) {
            ab.putAdditionalProperty("tool_calls", JsonValue.from(msg.toolCalls()));
        }
        return ChatCompletionMessageParam.ofAssistant(ab.build());
    }

    @SuppressWarnings("unchecked")
    private static ChatCompletionMessageParam buildUserMessage(ChatMessage msg) {
        if (msg.content() instanceof List<?> parts) {
            return ChatCompletionMessageParam.ofUser(
                    ChatCompletionUserMessageParam.builder()
                            .content(JsonValue.from(parts))
                            .build());
        }
        return ChatCompletionMessageParam.ofUser(
                ChatCompletionUserMessageParam.builder()
                        .content(textOrEmpty(msg.content()))
                        .build());
    }

    private static String textOrEmpty(Object value) {
        return value != null ? String.valueOf(value) : "";
    }

    static UsageInfo parseUsage(CompletionUsage usage) {
        if (usage == null) {
            return null;
        }
        return new UsageInfo(
                (int) usage.promptTokens(),
                (int) usage.completionTokens(),
                (int) usage.totalTokens(),
                extractCachedInputTokens(usage));
    }

    private static Integer extractCachedInputTokens(CompletionUsage usage) {
        Integer typed = usage.promptTokensDetails()
                .flatMap(CompletionUsage.PromptTokensDetails::cachedTokens)
                .filter(n -> n >= 0L)
                .map(Long::intValue)
                .orElse(null);
        if (typed != null) {
            return typed;
        }
        JsonValue details = usage._allProperties().get("prompt_tokens_details");
        if (details instanceof JsonObject obj) {
            JsonValue cached = obj.values().get("cached_tokens");
            if (cached instanceof JsonNumber num && num.value() != null && num.value().intValue() >= 0) {
                return num.value().intValue();
            }
        }
        return null;
    }

    static String normalizeBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return "https://api.openai.com/v1";
        }
        String trimmed = raw.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    static int resolveCompleteTimeoutSeconds(
            RuntimeModelProfile runtime, ChatCompletionRequest request) {
        return clampPositiveTimeout(
                request.timeoutSeconds(), runtime.requestTimeoutSeconds(), profileTimeoutCap(runtime));
    }

    static int resolveStreamTotalTimeoutSeconds(
            RuntimeModelProfile modelProfile, ChatCompletionRequest request) {
        int cap = profileTimeoutCap(modelProfile);
        Integer override = isPositive(request.totalTimeoutSeconds())
                ? request.totalTimeoutSeconds()
                : request.timeoutSeconds();
        return isPositive(override) ? Math.min(override, cap) : cap;
    }

    static int resolveStreamReadTimeoutSeconds(
            RuntimeModelProfile modelProfile,
            ChatCompletionRequest request,
            int totalTimeoutSec) {
        int base = modelProfile.requestTimeoutSeconds();
        int readTimeoutSec = isPositive(request.timeoutSeconds())
                ? Math.min(base, request.timeoutSeconds())
                : base;
        return Math.max(1, Math.min(readTimeoutSec, totalTimeoutSec));
    }

    private static int profileTimeoutCap(RuntimeModelProfile profile) {
        return Math.max(profile.requestTimeoutSeconds(), profile.executionTimeoutSeconds());
    }

    private static boolean isPositive(Integer value) {
        return value != null && value > 0;
    }

    private static int clampPositiveTimeout(Integer override, int fallback, int cap) {
        return isPositive(override) ? Math.max(1, Math.min(override, cap)) : Math.max(1, fallback);
    }

    static LlmClientException mapSdkException(
            Throwable ex, boolean cancelled, boolean totalTimedOut) {
        if (cancelled) {
            return new LlmClientException("llm_cancelled", 0, "LLM stream cancelled", ex);
        }
        if (totalTimedOut) {
            return new LlmClientException("llm_timeout", 0, "LLM stream timed out", ex);
        }
        LlmClientException mapped = findMappedCause(ex);
        if (mapped != null) {
            return mapped;
        }
        if (Thread.currentThread().isInterrupted()) {
            return new LlmClientException("llm_interrupted", 0, "LLM request interrupted", ex);
        }
        return new LlmClientException("llm_provider_error", 0, "LLM transport error", ex);
    }

    private static LlmClientException findMappedCause(Throwable ex) {
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            if (cur instanceof LlmClientException lce) {
                return lce;
            }
            if (cur instanceof OpenAIServiceException svc) {
                return mapServiceStatus(svc.statusCode(), ex);
            }
            if (HttpClientConfig.isTimeoutException(cur)) {
                return new LlmClientException("llm_timeout", 0, "LLM request timed out", ex);
            }
        }
        return null;
    }

    private static LlmClientException mapServiceStatus(int code, Throwable ex) {
        if (code == 401 || code == 403) {
            return new LlmClientException("llm_auth_failed", code, "LLM auth failed", ex);
        }
        if (code == 429) {
            return new LlmClientException("llm_rate_limited", code, "LLM rate limited", ex);
        }
        return new LlmClientException("llm_provider_error", code, "LLM HTTP " + code, ex);
    }

    static final class StreamAccumulator {

        private final StreamListener listener;
        private final StringBuilder contentBuf = new StringBuilder();
        private final StringBuilder reasoningBuf = new StringBuilder();
        private final Map<Integer, ToolCallAccumulator> toolAccumulators = new TreeMap<>();
        private String finishReason;
        private UsageInfo usage;
        private int chunkCount;

        StreamAccumulator(StreamListener listener) {
            this.listener = listener != null ? listener : new StreamListener() {
            };
        }

        void acceptChunk(ChatCompletionChunk chunk) {
            if (++chunkCount > MAX_STREAM_CHUNKS) {
                throw new LlmClientException("llm_protocol_error", "Stream chunk limit exceeded");
            }
            if (chunk._allProperties().containsKey("error")) {
                throw new LlmClientException("llm_provider_error", "Upstream stream error");
            }
            if (chunk.usage().isPresent()) {
                usage = parseUsage(chunk.usage().get());
            }
            for (ChatCompletionChunk.Choice choice : chunk.choices()) {
                acceptChoice(choice);
            }
        }

        StreamResult toResult() {
            List<MergedToolCall> mergedTools = new ArrayList<>(toolAccumulators.size());
            for (ToolCallAccumulator acc : toolAccumulators.values()) {
                mergedTools.add(
                        new MergedToolCall(
                                acc.id.toString(),
                                acc.name.toString(),
                                acc.arguments.toString()));
            }
            StreamResult result = new StreamResult(
                    contentBuf.toString(),
                    reasoningBuf.toString(),
                    List.copyOf(mergedTools),
                    finishReason,
                    usage);
            listener.onCompleted(result);
            return result;
        }

        private void acceptChoice(ChatCompletionChunk.Choice choice) {
            if (choice.finishReason().isPresent()) {
                finishReason = choice.finishReason().get().asString();
            }
            ChatCompletionChunk.Choice.Delta delta = choice.delta();
            if (delta == null) {
                return;
            }
            acceptReasoningDelta(delta);
            acceptContentDelta(delta);
            acceptToolCallDeltas(delta);
        }

        private void acceptReasoningDelta(ChatCompletionChunk.Choice.Delta delta) {
            String rDelta = extractReasoningDelta(delta);
            if (rDelta != null && !rDelta.isEmpty()) {
                appendBounded(reasoningBuf, rDelta);
                listener.onReasoningDelta(rDelta);
            }
        }

        private void acceptContentDelta(ChatCompletionChunk.Choice.Delta delta) {
            if (delta.content().isEmpty()) {
                return;
            }
            String cDelta = delta.content().get();
            if (!cDelta.isEmpty()) {
                appendBounded(contentBuf, cDelta);
                listener.onContentDelta(cDelta);
            }
        }

        private void acceptToolCallDeltas(ChatCompletionChunk.Choice.Delta delta) {
            if (delta.toolCalls().isEmpty()) {
                return;
            }
            for (ChatCompletionChunk.Choice.Delta.ToolCall tc : delta.toolCalls().get()) {
                accumulateToolCall(tc);
            }
        }

        private void accumulateToolCall(ChatCompletionChunk.Choice.Delta.ToolCall tc) {
            int idx = (int) tc.index();
            if (idx < 0 || idx >= MAX_TOOL_CALLS) {
                throw new LlmClientException("llm_protocol_error", "Tool call index out of bounds");
            }
            ToolCallAccumulator acc = toolAccumulators.computeIfAbsent(idx, k -> new ToolCallAccumulator());
            String idDelta = tc.id().orElse("");
            if (!idDelta.isEmpty()) {
                acc.id.append(idDelta);
            }
            String nameDelta = "";
            String argsDelta = "";
            if (tc.function().isPresent()) {
                var fn = tc.function().get();
                nameDelta = fn.name().orElse("");
                argsDelta = fn.arguments().orElse("");
                appendToolFunctionDelta(acc, nameDelta, argsDelta);
            }
            listener.onToolCallDelta(idx, idDelta, nameDelta, argsDelta);
        }

        private static void appendToolFunctionDelta(
                ToolCallAccumulator acc, String nameDelta, String argsDelta) {
            if (!nameDelta.isEmpty()) {
                acc.name.append(nameDelta);
            }
            if (!argsDelta.isEmpty()) {
                acc.argBytes += argsDelta.getBytes(StandardCharsets.UTF_8).length;
                if (acc.argBytes > MAX_TOOL_ARGUMENT_BYTES) {
                    throw new LlmClientException(
                            "llm_protocol_error", "Tool call arguments exceed byte limit");
                }
                acc.arguments.append(argsDelta);
            }
        }

        private static String extractReasoningDelta(ChatCompletionChunk.Choice.Delta delta) {
            Map<String, JsonValue> props = delta._allProperties();
            for (String key : List.of("reasoning_content", "reasoning")) {
                JsonValue val = props.get(key);
                if (val instanceof JsonString js) {
                    String text = js.value();
                    if (text != null && !text.isEmpty()) {
                        return text;
                    }
                }
            }
            return null;
        }

        private static void appendBounded(StringBuilder sb, String delta) {
            if (sb.length() + delta.length() > MAX_ACCUMULATED_TEXT_CHARS) {
                throw new LlmClientException(
                        "llm_protocol_error", "Accumulated text exceeds limit");
            }
            sb.append(delta);
        }
    }

    private static final class ToolCallAccumulator {
        final StringBuilder id = new StringBuilder();
        final StringBuilder name = new StringBuilder();
        final StringBuilder arguments = new StringBuilder();
        int argBytes;
    }
}
