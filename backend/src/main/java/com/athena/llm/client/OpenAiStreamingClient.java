package com.athena.llm.client;

import com.athena.config.HttpClientConfig;
import com.athena.config.JacksonConfig;
import com.athena.llm.enums.ReasoningEffort;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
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
    public static final Duration DEFAULT_CANCEL_POLL_INTERVAL = Duration.ofSeconds(1);
    public static final int MAX_EVENT_BYTES = 1024 * 1024;
    public static final int MAX_ACCUMULATED_TEXT_CHARS = 2 * 1024 * 1024;

    private static final ScheduledExecutorService WATCHDOG_EXECUTOR =
            Executors.newScheduledThreadPool(
                    2,
                    r -> {
                        Thread t = new Thread(r, "athena-llm-watchdog");
                        t.setDaemon(true);
                        return t;
                    });

    private final OkHttpClient httpClient;

    @Autowired
    public OpenAiStreamingClient(OkHttpClient httpClient) {
        this(httpClient, JacksonConfig.sharedSnakeCaseMapper());
    }

    public OpenAiStreamingClient(OkHttpClient httpClient, ObjectMapper objectMapper) {
        // 强制关闭自动重定向与 HTTPS 降级，避免外部传入未设防 client 时泄露 Authorization 与请求体
        this.httpClient =
                Objects.requireNonNull(httpClient, "httpClient must not be null")
                        .newBuilder()
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .build();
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
            Boolean parallelToolCalls) {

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
            this(messages, tools, toolChoice, maxTokens, temperature, timeoutSeconds, totalTimeoutSeconds, null, null, null);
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

    public record MergedToolCall(String id, String name, String arguments) {}

    public record StreamResult(
            String content,
            String reasoningContent,
            List<MergedToolCall> toolCalls,
            String finishReason,
            UsageInfo usage) {}

    public record CompleteResult(String content, String finishReason, UsageInfo usage) {}

    public interface StreamListener {
        default void onContentDelta(String delta) {}

        default void onReasoningDelta(String delta) {}

        default void onToolCallDelta(
                int index, String callId, String nameDelta, String argumentsDelta) {}

        default void onCompleted(StreamResult result) {}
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
        OpenAIClient sdkClient = buildSdkClient(runtime, timeoutSec, timeoutSec, null, null, null);
        ChatCompletionCreateParams params = buildParams(runtime, request, false);

        try {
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
        return stream(runtime, request, listener, null, DEFAULT_CANCEL_POLL_INTERVAL);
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
            Duration cancelPollInterval) {
        if (!modelProfile.supportsStream()) {
            throw new LlmClientException(
                    "llm_capability_error", "Model profile does not support streaming");
        }
        if (cancellationCheck != null && cancellationCheck.getAsBoolean()) {
            throw new LlmClientException("llm_cancelled", "LLM stream cancelled");
        }

        int profileTotalCap =
                Math.max(modelProfile.requestTimeoutSeconds(), modelProfile.executionTimeoutSeconds());
        int totalTimeoutSec;
        if (request.totalTimeoutSeconds() != null && request.totalTimeoutSeconds() > 0) {
            totalTimeoutSec = Math.min(request.totalTimeoutSeconds(), profileTotalCap);
        } else if (request.timeoutSeconds() != null && request.timeoutSeconds() > 0) {
            totalTimeoutSec = Math.min(request.timeoutSeconds(), profileTotalCap);
        } else {
            totalTimeoutSec = profileTotalCap;
        }

        int readTimeoutSec = modelProfile.requestTimeoutSeconds();
        if (request.timeoutSeconds() != null && request.timeoutSeconds() > 0) {
            readTimeoutSec = Math.min(readTimeoutSec, request.timeoutSeconds());
        }
        readTimeoutSec = Math.max(1, Math.min(readTimeoutSec, totalTimeoutSec));

        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean totalTimedOut = new AtomicBoolean(false);
        AtomicReference<Call> activeCallRef = new AtomicReference<>();
        AtomicReference<StreamResponse<ChatCompletionChunk>> activeStreamRef =
                new AtomicReference<>();
        OpenAIClient sdkClient =
                buildSdkClient(
                        modelProfile,
                        readTimeoutSec,
                        totalTimeoutSec,
                        activeCallRef,
                        cancelled,
                        totalTimedOut);
        ChatCompletionCreateParams params = buildParams(modelProfile, request, true);

        StreamListener safeListener = listener != null ? listener : new StreamListener() {};

        StringBuilder contentBuf = new StringBuilder();
        StringBuilder reasoningBuf = new StringBuilder();
        Map<Integer, ToolCallAccumulator> toolAccumulators = new TreeMap<>();
        String finishReason = null;
        UsageInfo usage = null;
        int chunkCount = 0;

        ScheduledFuture<?> cancelFuture = null;
        ScheduledFuture<?> totalTimeoutFuture = null;
        try {
            totalTimeoutFuture =
                    WATCHDOG_EXECUTOR.schedule(
                            () -> {
                                totalTimedOut.set(true);
                                Call call = activeCallRef.get();
                                if (call != null) {
                                    call.cancel();
                                }
                                closeQuietly(activeStreamRef.get());
                            },
                            totalTimeoutSec,
                            TimeUnit.SECONDS);

            if (cancellationCheck != null) {
                long pollMs =
                        Math.max(
                                20L,
                                (cancelPollInterval != null
                                                ? cancelPollInterval
                                                : DEFAULT_CANCEL_POLL_INTERVAL)
                                        .toMillis());
                cancelFuture =
                        WATCHDOG_EXECUTOR.scheduleAtFixedRate(
                                () -> {
                                    if (!cancelled.get() && cancellationCheck.getAsBoolean()) {
                                        cancelled.set(true);
                                        Call call = activeCallRef.get();
                                        if (call != null) {
                                            call.cancel();
                                        }
                                        closeQuietly(activeStreamRef.get());
                                    }
                                },
                                pollMs,
                                pollMs,
                                TimeUnit.MILLISECONDS);
            }

            try (StreamResponse<ChatCompletionChunk> streamResponse =
                    sdkClient.chat().completions().createStreaming(params)) {
                activeStreamRef.set(streamResponse);
                if (cancelled.get()
                        || (cancellationCheck != null && cancellationCheck.getAsBoolean())) {
                    cancelled.set(true);
                    throw new LlmClientException("llm_cancelled", "LLM stream cancelled");
                }
                if (totalTimedOut.get()) {
                    throw new LlmClientException("llm_timeout", "LLM stream total timeout");
                }

                Iterator<ChatCompletionChunk> it = streamResponse.stream().iterator();
            while (it.hasNext()) {
                if (cancelled.get()
                        || (cancellationCheck != null && cancellationCheck.getAsBoolean())) {
                    cancelled.set(true);
                    throw new LlmClientException("llm_cancelled", "LLM stream cancelled");
                }
                if (totalTimedOut.get()) {
                    throw new LlmClientException("llm_timeout", "LLM stream total timeout");
                }

                ChatCompletionChunk chunk = it.next();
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
                    if (choice.finishReason().isPresent()) {
                        finishReason = choice.finishReason().get().asString();
                    }
                    ChatCompletionChunk.Choice.Delta delta = choice.delta();
                    if (delta == null) {
                        continue;
                    }

                    String rDelta = extractReasoningDelta(delta);
                    if (rDelta != null && !rDelta.isEmpty()) {
                        appendBounded(reasoningBuf, rDelta);
                        safeListener.onReasoningDelta(rDelta);
                    }

                    if (delta.content().isPresent()) {
                        String cDelta = delta.content().get();
                        if (!cDelta.isEmpty()) {
                            appendBounded(contentBuf, cDelta);
                            safeListener.onContentDelta(cDelta);
                        }
                    }

                    if (delta.toolCalls().isPresent()) {
                        for (ChatCompletionChunk.Choice.Delta.ToolCall tc :
                                delta.toolCalls().get()) {
                            int idx = (int) tc.index();
                            if (idx < 0 || idx >= MAX_TOOL_CALLS) {
                                throw new LlmClientException(
                                        "llm_protocol_error", "Tool call index out of bounds");
                            }
                            ToolCallAccumulator acc =
                                    toolAccumulators.computeIfAbsent(
                                            idx, k -> new ToolCallAccumulator());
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
                                if (!nameDelta.isEmpty()) {
                                    acc.name.append(nameDelta);
                                }
                                if (!argsDelta.isEmpty()) {
                                    acc.argBytes += argsDelta.getBytes(StandardCharsets.UTF_8).length;
                                    if (acc.argBytes > MAX_TOOL_ARGUMENT_BYTES) {
                                        throw new LlmClientException(
                                                "llm_protocol_error",
                                                "Tool call arguments exceed byte limit");
                                    }
                                    acc.arguments.append(argsDelta);
                                }
                            }
                            safeListener.onToolCallDelta(idx, idDelta, nameDelta, argsDelta);
                        }
                    }
                }
            }

            if (cancelled.get()) {
                throw new LlmClientException("llm_cancelled", "LLM stream cancelled");
            }
            if (totalTimedOut.get()) {
                throw new LlmClientException("llm_timeout", "LLM stream total timeout");
            }

            List<MergedToolCall> mergedTools = new ArrayList<>(toolAccumulators.size());
            for (ToolCallAccumulator acc : toolAccumulators.values()) {
                mergedTools.add(
                        new MergedToolCall(
                                acc.id.toString(), acc.name.toString(), acc.arguments.toString()));
            }
            StreamResult result =
                    new StreamResult(
                            contentBuf.toString(),
                            reasoningBuf.toString(),
                            List.copyOf(mergedTools),
                            finishReason,
                            usage);
            safeListener.onCompleted(result);
            return result;
            }
        } catch (LlmClientException e) {
            throw e;
        } catch (Exception e) {
            throw mapSdkException(e, cancelled.get(), totalTimedOut.get());
        } finally {
            if (cancelFuture != null) {
                cancelFuture.cancel(false);
            }
            if (totalTimeoutFuture != null) {
                totalTimeoutFuture.cancel(false);
            }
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
        OkHttpClient.Builder clientBuilder =
                httpClient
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
        OkHttpClient callClient = clientBuilder.build();
        return OpenAIOkHttpClient.builder()
                .okHttpClient(callClient)
                .baseUrl(baseUrl)
                .apiKey(runtime.apiKey() != null ? runtime.apiKey() : "")
                .maxRetries(0)
                .build();
    }

    private static String extractReasoningDelta(ChatCompletionChunk.Choice.Delta delta) {
        Map<String, JsonValue> props = delta._allProperties();
        for (String key : List.of("reasoning_content", "reasoning")) {
            JsonValue val = props.get(key);
            if (val instanceof com.openai.core.JsonString js) {
                String text = js.value();
                if (text != null && !text.isEmpty()) {
                    return text;
                }
            }
        }
        return null;
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return "https://api.openai.com/v1";
        }
        String trimmed = raw.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static ChatCompletionCreateParams buildParams(
            RuntimeModelProfile runtime, ChatCompletionRequest req, boolean stream) {
        ChatCompletionCreateParams.Builder b =
                ChatCompletionCreateParams.builder().model(runtime.model());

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
            b.putAdditionalBodyProperty("reasoning_effort", JsonValue.from(req.reasoningEffort().value()));
        }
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

        if (req.messages() != null) {
            for (ChatMessage msg : req.messages()) {
                b.addMessage(toSdkMessage(msg));
            }
        }
        return b.build();
    }

    private static ChatCompletionMessageParam toSdkMessage(ChatMessage msg) {
        String role = msg.role() != null ? msg.role() : "user";
        return switch (role) {
            case "system" ->
                    ChatCompletionMessageParam.ofSystem(
                            ChatCompletionSystemMessageParam.builder()
                                    .content(String.valueOf(msg.content() != null ? msg.content() : ""))
                                    .build());
            case "assistant" -> {
                ChatCompletionAssistantMessageParam.Builder ab =
                        ChatCompletionAssistantMessageParam.builder();
                if (msg.content() != null) {
                    ab.content(String.valueOf(msg.content()));
                }
                if (msg.toolCalls() != null && !msg.toolCalls().isEmpty()) {
                    ab.putAdditionalProperty("tool_calls", JsonValue.from(msg.toolCalls()));
                }
                yield ChatCompletionMessageParam.ofAssistant(ab.build());
            }
            case "tool" ->
                    ChatCompletionMessageParam.ofTool(
                            ChatCompletionToolMessageParam.builder()
                                    .toolCallId(msg.toolCallId() != null ? msg.toolCallId() : "")
                                    .content(String.valueOf(msg.content() != null ? msg.content() : ""))
                                    .build());
            default -> {
                if (msg.content() instanceof List<?> parts) {
                    yield ChatCompletionMessageParam.ofUser(
                            ChatCompletionUserMessageParam.builder()
                                    .content(JsonValue.from(parts))
                                    .build());
                }
                yield ChatCompletionMessageParam.ofUser(
                        ChatCompletionUserMessageParam.builder()
                                .content(String.valueOf(msg.content() != null ? msg.content() : ""))
                                .build());
            }
        };
    }

    private static int resolveCompleteTimeoutSeconds(
            RuntimeModelProfile runtime, ChatCompletionRequest request) {
        int cap = Math.max(runtime.requestTimeoutSeconds(), runtime.executionTimeoutSeconds());
        if (request.timeoutSeconds() != null && request.timeoutSeconds() > 0) {
            return Math.max(1, Math.min(request.timeoutSeconds(), cap));
        }
        return Math.max(1, runtime.requestTimeoutSeconds());
    }

    private static UsageInfo parseUsage(CompletionUsage usage) {
        if (usage == null) {
            return null;
        }
        return new UsageInfo(
                (int) usage.promptTokens(),
                (int) usage.completionTokens(),
                (int) usage.totalTokens());
    }

    private static void appendBounded(StringBuilder sb, String delta) {
        if (sb.length() + delta.length() > MAX_ACCUMULATED_TEXT_CHARS) {
            throw new LlmClientException("llm_protocol_error", "Accumulated text exceeds limit");
        }
        sb.append(delta);
    }

    private static LlmClientException mapSdkException(
            Throwable ex, boolean cancelled, boolean totalTimedOut) {
        if (cancelled) {
            return new LlmClientException("llm_cancelled", 0, "LLM stream cancelled", ex);
        }
        if (totalTimedOut) {
            return new LlmClientException("llm_timeout", 0, "LLM stream timed out", ex);
        }
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            if (cur instanceof LlmClientException lce) {
                return lce;
            }
            if (cur instanceof OpenAIServiceException svc) {
                int code = svc.statusCode();
                if (code == 401 || code == 403) {
                    return new LlmClientException("llm_auth_failed", code, "LLM auth failed", ex);
                }
                if (code == 429) {
                    return new LlmClientException("llm_rate_limited", code, "LLM rate limited", ex);
                }
                return new LlmClientException("llm_provider_error", code, "LLM HTTP " + code, ex);
            }
            if (HttpClientConfig.isTimeoutException(cur)) {
                return new LlmClientException("llm_timeout", 0, "LLM request timed out", ex);
            }
        }
        if (Thread.currentThread().isInterrupted()) {
            return new LlmClientException("llm_interrupted", 0, "LLM request interrupted", ex);
        }
        return new LlmClientException("llm_provider_error", 0, "LLM transport error", ex);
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

    private static final class ToolCallAccumulator {
        final StringBuilder id = new StringBuilder();
        final StringBuilder name = new StringBuilder();
        final StringBuilder arguments = new StringBuilder();
        int argBytes;
    }
}
