package com.athena.llm.provider.protocol;

import com.athena.config.HttpClientConfig;
import com.athena.llm.client.LlmClientException;
import com.athena.llm.client.LlmCompleteResult;
import com.athena.llm.client.LlmContentPart;
import com.athena.llm.client.LlmFinishReason;
import com.athena.llm.client.LlmJsonSchemaFormat;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRequest;
import com.athena.llm.client.LlmRole;
import com.athena.llm.client.LlmStreamListener;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmStreamWatchdog;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.client.LlmToolChoice;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.client.LlmUsage;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.provider.ProviderAuthScheme;
import com.athena.llm.provider.SafePublicDns;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.springframework.stereotype.Component;

/**
 * OpenAI Chat Completions 协议适配器（基于官方 com.openai:openai-java SDK）。
 */
@Component
public class OpenAiChatCompletionsAdapter implements LlmProtocolAdapter {

    public static final int MAX_STREAM_CHUNKS = 65_536;
    public static final int MAX_TOOL_CALLS = 8;
    public static final int MAX_TOOL_ARGUMENT_BYTES = 64 * 1024;
    public static final int MAX_ACCUMULATED_TEXT_CHARS = 2 * 1024 * 1024;

    private final OkHttpClient baseHttpClient;
    private final SafePublicDns safePublicDns;
    private final LlmStreamWatchdog watchdog;

    public OpenAiChatCompletionsAdapter(
            OkHttpClient httpClient, SafePublicDns safePublicDns, LlmStreamWatchdog watchdog) {
        this.safePublicDns = Objects.requireNonNull(safePublicDns, "safePublicDns must not be null");
        this.watchdog = Objects.requireNonNull(watchdog, "watchdog must not be null");
        this.baseHttpClient = Objects.requireNonNull(httpClient, "httpClient must not be null")
                .newBuilder()
                .dns(this.safePublicDns)
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
    }

    @Override
    public LlmProtocol protocol() {
        return LlmProtocol.CHAT_COMPLETIONS;
    }

    @Override
    public LlmCompleteResult complete(
            RuntimeModelProfile runtime,
            LlmRequest request,
            ProviderAuthScheme authScheme,
            Map<String, String> extraHeaders,
            int timeoutSeconds) {
        try {
            OpenAIClient sdkClient = buildSdkClient(
                    runtime,
                    authScheme,
                    extraHeaders,
                    timeoutSeconds,
                    timeoutSeconds,
                    null,
                    null,
                    null);
            ChatCompletionCreateParams params = buildParams(runtime, request, false);
            ChatCompletion completion = sdkClient.chat().completions().create(params);
            if (completion.choices().isEmpty()) {
                throw new LlmClientException("llm_protocol_error", "Missing choices in response");
            }
            ChatCompletion.Choice first = completion.choices().get(0);
            LlmFinishReason finishReason = LlmFinishReason.fromOpenAi(first.finishReason().asString());
            String content = first.message().content().orElse("");
            LlmUsage usage = parseUsage(completion.usage().orElse(null));
            return new LlmCompleteResult(content, finishReason, usage);
        } catch (LlmClientException e) {
            throw e;
        } catch (Exception e) {
            throw mapSdkException(e, false, false);
        }
    }

    @Override
    public LlmStreamResult stream(
            RuntimeModelProfile runtime,
            LlmRequest request,
            LlmStreamListener listener,
            ProviderAuthScheme authScheme,
            Map<String, String> extraHeaders,
            int readTimeoutSeconds,
            int totalTimeoutSeconds,
            BooleanSupplier cancellationCheck,
            Duration cancelPollInterval) {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean totalTimedOut = new AtomicBoolean(false);
        AtomicReference<Call> activeCallRef = new AtomicReference<>();
        AtomicReference<AutoCloseable> activeStreamRef = new AtomicReference<>();

        OpenAIClient sdkClient = buildSdkClient(
                runtime,
                authScheme,
                extraHeaders,
                readTimeoutSeconds,
                totalTimeoutSeconds,
                activeCallRef,
                cancelled,
                totalTimedOut);
        ChatCompletionCreateParams params = buildParams(runtime, request, true);

        ScheduledFuture<?> cancelFuture = watchdog.scheduleCancellationWatch(
                cancellationCheck,
                cancelPollInterval,
                cancelPollInterval,
                cancelled,
                activeCallRef,
                activeStreamRef);
        ScheduledFuture<?> totalTimeoutFuture = watchdog.scheduleTotalTimeout(
                totalTimeoutSeconds, totalTimedOut, activeCallRef, activeStreamRef);
        try {
            return consumeStream(
                    sdkClient, params, listener, cancelled, totalTimedOut, activeStreamRef);
        } catch (LlmClientException e) {
            throw e;
        } catch (Exception e) {
            throw mapSdkException(e, cancelled.get(), totalTimedOut.get());
        } finally {
            watchdog.cancelFutureSafely(cancelFuture);
            watchdog.cancelFutureSafely(totalTimeoutFuture);
        }
    }

    private LlmStreamResult consumeStream(
            OpenAIClient sdkClient,
            ChatCompletionCreateParams params,
            LlmStreamListener listener,
            AtomicBoolean cancelled,
            AtomicBoolean totalTimedOut,
            AtomicReference<AutoCloseable> activeStreamRef) {
        StreamAccumulator accumulator = new StreamAccumulator(listener);
        try (StreamResponse<ChatCompletionChunk> streamResponse =
                sdkClient.chat().completions().createStreaming(params)) {
            activeStreamRef.set(streamResponse);
            checkAbortState(cancelled, totalTimedOut);
            Iterator<ChatCompletionChunk> it = streamResponse.stream().iterator();
            while (it.hasNext()) {
                checkAbortState(cancelled, totalTimedOut);
                accumulator.acceptChunk(it.next());
            }
            checkAbortState(cancelled, totalTimedOut);
            return accumulator.toResult();
        }
    }

    private static void checkAbortState(AtomicBoolean cancelled, AtomicBoolean totalTimedOut) {
        if (cancelled.get()) {
            throw new LlmClientException("llm_cancelled", "LLM stream cancelled");
        }
        if (totalTimedOut.get()) {
            throw new LlmClientException("llm_timeout", "LLM stream total timeout");
        }
    }

    private OpenAIClient buildSdkClient(
            RuntimeModelProfile runtime,
            ProviderAuthScheme authScheme,
            Map<String, String> extraHeaders,
            int readTimeoutSec,
            int totalTimeoutSec,
            AtomicReference<Call> activeCallRef,
            AtomicBoolean cancelled,
            AtomicBoolean totalTimedOut) {
        String baseUrl = normalizeBaseUrl(runtime.baseUrl());
        String apiKey = runtime.apiKey() != null ? runtime.apiKey() : "";
        OkHttpClient.Builder clientBuilder = baseHttpClient
                .newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(15, Math.max(1, readTimeoutSec))))
                .readTimeout(Duration.ofSeconds(Math.max(1, readTimeoutSec)))
                .callTimeout(Duration.ofSeconds(Math.max(1, totalTimeoutSec)))
                .dns(safePublicDns)
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(chain -> {
                    if (activeCallRef != null) {
                        Call call = chain.call();
                        activeCallRef.set(call);
                        if ((cancelled != null && cancelled.get())
                                || (totalTimedOut != null && totalTimedOut.get())) {
                            call.cancel();
                        }
                    }
                    Request rewritten = rewriteAuthAndHeaders(
                            chain.request(), authScheme, apiKey, extraHeaders);
                    return chain.proceed(rewritten);
                });
        return OpenAIOkHttpClient.builder()
                .okHttpClient(clientBuilder.build())
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .maxRetries(0)
                .build();
    }

    static Request rewriteAuthAndHeaders(
            Request original,
            ProviderAuthScheme authScheme,
            String apiKey,
            Map<String, String> extraHeaders) {
        Request.Builder rb = original.newBuilder()
                .removeHeader("Authorization")
                .removeHeader("x-api-key");
        if (authScheme == ProviderAuthScheme.X_API_KEY) {
            rb.header("x-api-key", apiKey);
        } else {
            rb.header("Authorization", "Bearer " + apiKey);
        }
        if (extraHeaders != null) {
            for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                String k = entry.getKey();
                String v = entry.getValue();
                if (k == null || k.isBlank() || v == null || v.isBlank()) {
                    continue;
                }
                if ("authorization".equalsIgnoreCase(k)
                        || "x-api-key".equalsIgnoreCase(k)
                        || "content-type".equalsIgnoreCase(k)) {
                    continue;
                }
                rb.header(k.strip(), v.strip());
            }
        }
        return rb.build();
    }

    public static ChatCompletionCreateParams buildParams(
            RuntimeModelProfile runtime, LlmRequest req, boolean stream) {
        ChatCompletionCreateParams.Builder b =
                ChatCompletionCreateParams.builder().model(runtime.model());
        applySamplingOptions(b, runtime, req);
        applyStreamAndToolOptions(b, req, stream);
        for (LlmMessage msg : req.messages()) {
            b.addMessage(toSdkMessage(msg));
        }
        return b.build();
    }

    private static void applySamplingOptions(
            ChatCompletionCreateParams.Builder b, RuntimeModelProfile runtime, LlmRequest req) {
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
            ChatCompletionCreateParams.Builder b, LlmRequest req, boolean stream) {
        if (stream) {
            b.streamOptions(ChatCompletionStreamOptions.builder().includeUsage(true).build());
        }
        if (req.tools() != null && !req.tools().isEmpty()) {
            b.putAdditionalBodyProperty("tools", JsonValue.from(toOpenAiTools(req.tools())));
            if (Boolean.TRUE.equals(req.parallelToolCalls())) {
                b.putAdditionalBodyProperty("parallel_tool_calls", JsonValue.from(true));
            }
        }
        if (req.toolChoice() != null) {
            b.putAdditionalBodyProperty(
                    "tool_choice", JsonValue.from(toOpenAiToolChoice(req.toolChoice())));
        }
        if (req.promptCacheKey() != null && !req.promptCacheKey().isBlank()) {
            b.putAdditionalBodyProperty(
                    "prompt_cache_key", JsonValue.from(req.promptCacheKey().strip()));
        }
        LlmJsonSchemaFormat rf = req.responseFormat();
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

    private static List<Map<String, Object>> toOpenAiTools(List<LlmToolDefinition> tools) {
        List<Map<String, Object>> result = new ArrayList<>(tools.size());
        for (LlmToolDefinition def : tools) {
            Map<String, Object> fn = new LinkedHashMap<>();
            fn.put("name", def.name());
            fn.put("description", def.description());
            fn.put("parameters", def.inputSchema());
            result.add(Map.of("type", "function", "function", fn));
        }
        return result;
    }

    private static String toOpenAiToolChoice(LlmToolChoice choice) {
        return switch (choice) {
            case AUTO -> "auto";
            case REQUIRED -> "required";
            case NONE -> "none";
        };
    }

    static ChatCompletionMessageParam toSdkMessage(LlmMessage msg) {
        LlmRole role = msg.role() != null ? msg.role() : LlmRole.USER;
        return switch (role) {
            case SYSTEM ->
                ChatCompletionMessageParam.ofSystem(
                        ChatCompletionSystemMessageParam.builder()
                                .content(msg.plainText())
                                .build());
            case ASSISTANT -> buildAssistantMessage(msg);
            case TOOL ->
                ChatCompletionMessageParam.ofTool(
                        ChatCompletionToolMessageParam.builder()
                                .toolCallId(msg.toolCallId() != null ? msg.toolCallId() : "")
                                .content(msg.plainText())
                                .build());
            case USER -> buildUserMessage(msg);
        };
    }

    private static ChatCompletionMessageParam buildAssistantMessage(LlmMessage msg) {
        ChatCompletionAssistantMessageParam.Builder ab =
                ChatCompletionAssistantMessageParam.builder();
        String text = msg.plainText();
        if (!text.isEmpty() || msg.toolCalls().isEmpty()) {
            ab.content(text);
        }
        if (!msg.toolCalls().isEmpty()) {
            List<Map<String, Object>> calls = new ArrayList<>(msg.toolCalls().size());
            for (LlmToolCall tc : msg.toolCalls()) {
                Map<String, Object> fn = new LinkedHashMap<>();
                fn.put("name", tc.name());
                fn.put("arguments", tc.argumentsJson());
                Map<String, Object> callMap = new LinkedHashMap<>();
                callMap.put("id", tc.id());
                callMap.put("type", "function");
                callMap.put("function", fn);
                calls.add(callMap);
            }
            ab.putAdditionalProperty("tool_calls", JsonValue.from(calls));
        }
        return ChatCompletionMessageParam.ofAssistant(ab.build());
    }

    private static ChatCompletionMessageParam buildUserMessage(LlmMessage msg) {
        boolean hasImage = false;
        for (LlmContentPart part : msg.parts()) {
            if (part instanceof LlmContentPart.ImageDataPart) {
                hasImage = true;
                break;
            }
        }
        if (!hasImage) {
            return ChatCompletionMessageParam.ofUser(
                    ChatCompletionUserMessageParam.builder()
                            .content(msg.plainText())
                            .build());
        }
        List<Map<String, Object>> openAiParts = new ArrayList<>(msg.parts().size());
        for (LlmContentPart part : msg.parts()) {
            if (part instanceof LlmContentPart.TextPart textPart) {
                openAiParts.add(Map.of("type", "text", "text", textPart.text()));
            } else if (part instanceof LlmContentPart.ImageDataPart img) {
                String dataUrl = "data:" + img.mediaType() + ";base64," + img.base64Data();
                openAiParts.add(Map.of("type", "image_url", "image_url", Map.of("url", dataUrl)));
            }
        }
        return ChatCompletionMessageParam.ofUser(
                ChatCompletionUserMessageParam.builder()
                        .content(JsonValue.from(openAiParts))
                        .build());
    }

    public static LlmUsage parseUsage(CompletionUsage usage) {
        if (usage == null) {
            return null;
        }
        return new LlmUsage(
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
            if (cached instanceof JsonNumber num
                    && num.value() != null
                    && num.value().intValue() >= 0) {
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
                return mapServiceStatus(svc, ex);
            }
            if (HttpClientConfig.isTimeoutException(cur)) {
                return new LlmClientException("llm_timeout", 0, "LLM request timed out", ex);
            }
        }
        return null;
    }

    private static LlmClientException mapServiceStatus(OpenAIServiceException svc, Throwable ex) {
        int code = svc.statusCode();
        String requestId = extractRequestId(svc);
        if (code == 401 || code == 403) {
            return new LlmClientException("llm_auth_failed", code, "LLM auth failed", requestId, ex);
        }
        if (code == 429) {
            return new LlmClientException(
                    "llm_rate_limited", code, "LLM rate limited", requestId, ex);
        }
        return new LlmClientException(
                "llm_provider_error", code, "LLM HTTP " + code, requestId, ex);
    }

    private static String extractRequestId(OpenAIServiceException svc) {
        if (svc.headers() == null) {
            return null;
        }
        List<String> values = svc.headers().values("x-request-id");
        if (values != null && !values.isEmpty()) {
            return values.get(0);
        }
        return null;
    }

    static final class StreamAccumulator {

        private final LlmStreamListener listener;
        private final StringBuilder contentBuf = new StringBuilder();
        private final StringBuilder reasoningBuf = new StringBuilder();
        private final Map<Integer, ToolCallAccumulator> toolAccumulators = new TreeMap<>();
        private LlmFinishReason finishReason = LlmFinishReason.UNKNOWN;
        private LlmUsage usage;
        private int chunkCount;

        StreamAccumulator(LlmStreamListener listener) {
            this.listener = listener != null ? listener : new LlmStreamListener() {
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

        LlmStreamResult toResult() {
            List<LlmToolCall> mergedTools = new ArrayList<>(toolAccumulators.size());
            for (ToolCallAccumulator acc : toolAccumulators.values()) {
                mergedTools.add(
                        new LlmToolCall(
                                acc.id.toString(),
                                acc.name.toString(),
                                acc.arguments.toString()));
            }
            LlmStreamResult result = new LlmStreamResult(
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
                finishReason = LlmFinishReason.fromOpenAi(choice.finishReason().get().asString());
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
            ToolCallAccumulator acc =
                    toolAccumulators.computeIfAbsent(idx, k -> new ToolCallAccumulator());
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
