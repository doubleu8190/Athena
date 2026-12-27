package com.athena.llm.provider.protocol;

import com.athena.common.execution.ExecutionControl;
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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.springframework.stereotype.Component;

@Component
public class OpenAiChatCompletionsAdapter implements LlmProtocolAdapter {

    public static final int MAX_STREAM_CHUNKS = 65_536;
    public static final int MAX_TOOL_CALLS = 8;
    public static final int MAX_TOOL_ARGUMENT_BYTES = 64 * 1024;
    public static final int MAX_ACCUMULATED_TEXT_CHARS = 2 * 1024 * 1024;

    private static final int MAX_CONNECT_TIMEOUT_SECONDS = 15;
    private static final int HTTP_UNAUTHORIZED = 401;
    private static final int HTTP_FORBIDDEN = 403;
    private static final int HTTP_TOO_MANY_REQUESTS = 429;

    private static final String DEFAULT_BASE_URL = "https://api.openai.com/v1";
    private static final String HEADER_AUTHORIZATION = "Authorization";
    private static final String HEADER_API_KEY = "x-api-key";
    private static final String HEADER_REQUEST_ID = "x-request-id";
    private static final Set<String> RESERVED_HEADERS = Set.of("authorization", "x-api-key", "content-type");
    private static final List<String> REASONING_DELTA_KEYS = List.of("reasoning_content", "reasoning");

    private record TimeoutConfig(int readSeconds, int totalSeconds) {
        Duration connectTimeout() {
            return Duration.ofSeconds(Math.min(MAX_CONNECT_TIMEOUT_SECONDS, Math.max(1, readSeconds)));
        }

        Duration readTimeout() {
            return Duration.ofSeconds(Math.max(1, readSeconds));
        }

        Duration callTimeout() {
            return Duration.ofSeconds(Math.max(1, totalSeconds));
        }
    }

    // 集中管理流式取消与超时状态，避免在 buildSdkClient / consumeStream 间传递多个原子引用
    private static final class StreamAbortState {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean totalTimedOut = new AtomicBoolean(false);
        private final AtomicReference<Call> activeCallRef = new AtomicReference<>();
        private final AtomicReference<AutoCloseable> activeStreamRef = new AtomicReference<>();

        void trackCall(Call call) {
            activeCallRef.set(call);
            if (cancelled.get() || totalTimedOut.get()) {
                call.cancel();
            }
        }

        void trackStream(AutoCloseable stream) {
            activeStreamRef.set(stream);
        }

        void markCancelled(LlmStreamWatchdog watchdog) {
            cancelled.set(true);
            watchdog.abortActiveStream(activeCallRef, activeStreamRef);
        }

        ScheduledFuture<?> scheduleTotalTimeout(LlmStreamWatchdog watchdog, int totalTimeoutSeconds) {
            return watchdog.scheduleTotalTimeout(
                    totalTimeoutSeconds, totalTimedOut, activeCallRef, activeStreamRef);
        }

        void checkNotAborted() {
            if (cancelled.get()) {
                throw new LlmClientException("llm_cancelled", "LLM stream cancelled");
            }
            if (totalTimedOut.get()) {
                throw new LlmClientException("llm_timeout", "LLM stream total timeout");
            }
        }

        boolean isCancelled() {
            return cancelled.get();
        }

        boolean isTotalTimedOut() {
            return totalTimedOut.get();
        }
    }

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
                    new TimeoutConfig(timeoutSeconds, timeoutSeconds),
                    null);
            ChatCompletionCreateParams params = buildParams(runtime, request, false);
            ChatCompletion completion = sdkClient.chat().completions().create(params);
            if (completion.choices().isEmpty()) {
                throw new LlmClientException("llm_protocol_error", "Missing choices in response");
            }
            ChatCompletion.Choice firstChoice = completion.choices().getFirst();
            LlmFinishReason finishReason = LlmFinishReason.fromOpenAi(firstChoice.finishReason().asString());
            String content = firstChoice.message().content().orElse("");
            LlmUsage usage = parseUsage(completion.usage().orElse(null));
            return new LlmCompleteResult(content, finishReason, usage);
        } catch (LlmClientException ex) {
            throw ex;
        } catch (Exception ex) {
            throw mapSdkException(ex, false, false);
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
            ExecutionControl control) {
        ExecutionControl effectiveControl = control != null ? control : ExecutionControl.NONE;
        if (effectiveControl.isCancelled()) {
            throw new LlmClientException("llm_cancelled", "LLM stream cancelled");
        }
        StreamAbortState abortState = new StreamAbortState();
        OpenAIClient sdkClient = buildSdkClient(
                runtime,
                authScheme,
                extraHeaders,
                new TimeoutConfig(readTimeoutSeconds, totalTimeoutSeconds),
                abortState);
        ChatCompletionCreateParams params = buildParams(runtime, request, true);

        ScheduledFuture<?> totalTimeoutFuture = abortState.scheduleTotalTimeout(watchdog, totalTimeoutSeconds);
        try (AutoCloseable cancelGuard = effectiveControl.bind(() -> abortState.markCancelled(watchdog))) {
            return consumeStream(sdkClient, params, listener, abortState);
        } catch (LlmClientException ex) {
            throw ex;
        } catch (Exception ex) {
            throw mapSdkException(ex, abortState.isCancelled(), abortState.isTotalTimedOut());
        } finally {
            watchdog.cancelFutureSafely(totalTimeoutFuture);
        }
    }

    private LlmStreamResult consumeStream(
            OpenAIClient sdkClient,
            ChatCompletionCreateParams params,
            LlmStreamListener listener,
            StreamAbortState abortState) {
        StreamAccumulator accumulator = new StreamAccumulator(listener);
        try (StreamResponse<ChatCompletionChunk> streamResponse = sdkClient.chat().completions()
                .createStreaming(params)) {
            abortState.trackStream(streamResponse);
            abortState.checkNotAborted();
            Iterator<ChatCompletionChunk> iterator = streamResponse.stream().iterator();
            while (iterator.hasNext()) {
                abortState.checkNotAborted();
                accumulator.acceptChunk(iterator.next());
            }
            abortState.checkNotAborted();
            return accumulator.toResult();
        }
    }

    private OpenAIClient buildSdkClient(
            RuntimeModelProfile runtime,
            ProviderAuthScheme authScheme,
            Map<String, String> extraHeaders,
            TimeoutConfig timeouts,
            StreamAbortState abortState) {
        String baseUrl = normalizeBaseUrl(runtime.baseUrl());
        String apiKey = runtime.apiKey() != null ? runtime.apiKey() : "";
        OkHttpClient.Builder clientBuilder = baseHttpClient
                .newBuilder()
                .connectTimeout(timeouts.connectTimeout())
                .readTimeout(timeouts.readTimeout())
                .callTimeout(timeouts.callTimeout())
                .dns(safePublicDns)
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(chain -> {
                    if (abortState != null) {
                        abortState.trackCall(chain.call());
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
        Request.Builder requestBuilder = original.newBuilder()
                .removeHeader(HEADER_AUTHORIZATION)
                .removeHeader(HEADER_API_KEY);
        if (authScheme == ProviderAuthScheme.X_API_KEY) {
            requestBuilder.header(HEADER_API_KEY, apiKey);
        } else {
            requestBuilder.header(HEADER_AUTHORIZATION, "Bearer " + apiKey);
        }
        applyExtraHeaders(requestBuilder, extraHeaders);
        return requestBuilder.build();
    }

    private static void applyExtraHeaders(
            Request.Builder requestBuilder, Map<String, String> extraHeaders) {
        if (extraHeaders == null) {
            return;
        }
        for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
            String headerName = entry.getKey();
            String headerValue = entry.getValue();
            if (headerName == null || headerName.isBlank() || headerValue == null || headerValue.isBlank()) {
                continue;
            }
            if (RESERVED_HEADERS.contains(headerName.toLowerCase(Locale.ROOT))) {
                continue;
            }
            requestBuilder.header(headerName.strip(), headerValue.strip());
        }
    }

    public static ChatCompletionCreateParams buildParams(
            RuntimeModelProfile runtime, LlmRequest request, boolean stream) {
        ChatCompletionCreateParams.Builder paramsBuilder = ChatCompletionCreateParams.builder()
                .model(runtime.model());
        applySamplingOptions(paramsBuilder, runtime, request);
        applyStreamAndToolOptions(paramsBuilder, request, stream);
        for (LlmMessage message : request.messages()) {
            paramsBuilder.addMessage(toSdkMessage(message));
        }
        return paramsBuilder.build();
    }

    private static void applySamplingOptions(
            ChatCompletionCreateParams.Builder paramsBuilder, RuntimeModelProfile runtime, LlmRequest request) {
        if (request.maxTokens() != null && request.maxTokens() > 0) {
            paramsBuilder.maxCompletionTokens(request.maxTokens().longValue());
        } else if (runtime.maxOutputTokens() > 0) {
            paramsBuilder.maxCompletionTokens((long) runtime.maxOutputTokens());
        }
        if (request.temperature() != null) {
            paramsBuilder.temperature(request.temperature());
        } else if (runtime.temperature() != null) {
            paramsBuilder.temperature(runtime.temperature());
        }
        if (request.topP() != null) {
            paramsBuilder.topP(request.topP());
        }
        if (request.reasoningEffort() != null) {
            paramsBuilder.putAdditionalBodyProperty(
                    "reasoning_effort", JsonValue.from(request.reasoningEffort().value()));
        }
    }

    private static void applyStreamAndToolOptions(
            ChatCompletionCreateParams.Builder paramsBuilder, LlmRequest request, boolean stream) {
        if (stream) {
            paramsBuilder.streamOptions(ChatCompletionStreamOptions.builder().includeUsage(true).build());
        }
        if (request.tools() != null && !request.tools().isEmpty()) {
            paramsBuilder.putAdditionalBodyProperty("tools", JsonValue.from(toOpenAiTools(request.tools())));
            if (Boolean.TRUE.equals(request.parallelToolCalls())) {
                paramsBuilder.putAdditionalBodyProperty("parallel_tool_calls", JsonValue.from(true));
            }
        }
        if (request.toolChoice() != null) {
            paramsBuilder.putAdditionalBodyProperty(
                    "tool_choice", JsonValue.from(toOpenAiToolChoice(request.toolChoice())));
        }
        if (request.promptCacheKey() != null && !request.promptCacheKey().isBlank()) {
            paramsBuilder.putAdditionalBodyProperty(
                    "prompt_cache_key", JsonValue.from(request.promptCacheKey().strip()));
        }
        LlmJsonSchemaFormat responseFormat = request.responseFormat();
        if (responseFormat != null) {
            paramsBuilder.putAdditionalBodyProperty(
                    "response_format",
                    JsonValue.from(Map.of(
                            "type", "json_schema",
                            "json_schema", Map.of(
                                    "name", responseFormat.name(),
                                    "strict", responseFormat.strict(),
                                    "schema", responseFormat.schema()))));
        }
    }

    private static List<Map<String, Object>> toOpenAiTools(List<LlmToolDefinition> tools) {
        List<Map<String, Object>> result = new ArrayList<>(tools.size());
        for (LlmToolDefinition definition : tools) {
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", definition.name());
            function.put("description", definition.description());
            function.put("parameters", definition.inputSchema());
            result.add(Map.of("type", "function", "function", function));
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

    static ChatCompletionMessageParam toSdkMessage(LlmMessage message) {
        LlmRole role = message.role() != null ? message.role() : LlmRole.USER;
        return switch (role) {
            case SYSTEM ->
                ChatCompletionMessageParam.ofSystem(
                        ChatCompletionSystemMessageParam.builder()
                                .content(message.plainText())
                                .build());
            case ASSISTANT -> buildAssistantMessage(message);
            case TOOL ->
                ChatCompletionMessageParam.ofTool(
                        ChatCompletionToolMessageParam.builder()
                                .toolCallId(message.toolCallId() != null ? message.toolCallId() : "")
                                .content(message.plainText())
                                .build());
            case USER -> buildUserMessage(message);
        };
    }

    private static ChatCompletionMessageParam buildAssistantMessage(LlmMessage message) {
        ChatCompletionAssistantMessageParam.Builder assistantBuilder =
                ChatCompletionAssistantMessageParam.builder();
        String text = message.plainText();
        if (!text.isEmpty() || message.toolCalls().isEmpty()) {
            assistantBuilder.content(text);
        }
        if (!message.toolCalls().isEmpty()) {
            List<Map<String, Object>> calls = new ArrayList<>(message.toolCalls().size());
            for (LlmToolCall toolCall : message.toolCalls()) {
                Map<String, Object> function = new LinkedHashMap<>();
                function.put("name", toolCall.name());
                function.put("arguments", toolCall.argumentsJson());
                Map<String, Object> callMap = new LinkedHashMap<>();
                callMap.put("id", toolCall.id());
                callMap.put("type", "function");
                callMap.put("function", function);
                calls.add(callMap);
            }
            assistantBuilder.putAdditionalProperty("tool_calls", JsonValue.from(calls));
        }
        return ChatCompletionMessageParam.ofAssistant(assistantBuilder.build());
    }

    private static ChatCompletionMessageParam buildUserMessage(LlmMessage message) {
        boolean hasImage = message.parts().stream()
                .anyMatch(LlmContentPart.ImageDataPart.class::isInstance);
        if (!hasImage) {
            return ChatCompletionMessageParam.ofUser(
                    ChatCompletionUserMessageParam.builder()
                            .content(message.plainText())
                            .build());
        }
        List<Map<String, Object>> openAiParts = new ArrayList<>(message.parts().size());
        for (LlmContentPart part : message.parts()) {
            Map<String, Object> mapped = toOpenAiContentPart(part);
            if (mapped != null) {
                openAiParts.add(mapped);
            }
        }
        return ChatCompletionMessageParam.ofUser(
                ChatCompletionUserMessageParam.builder()
                        .content(JsonValue.from(openAiParts))
                        .build());
    }

    private static Map<String, Object> toOpenAiContentPart(LlmContentPart part) {
        return switch (part) {
            case LlmContentPart.TextPart textPart -> Map.of("type", "text", "text", textPart.text());
            case LlmContentPart.ImageDataPart imagePart -> Map.of(
                    "type", "image_url",
                    "image_url", Map.of(
                            "url", "data:" + imagePart.mediaType() + ";base64," + imagePart.base64Data()));
            case null, default -> null;
        };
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
                .filter(count -> count >= 0L)
                .map(Long::intValue)
                .orElse(null);
        if (typed != null) {
            return typed;
        }
        JsonValue details = usage._allProperties().get("prompt_tokens_details");
        if (details instanceof JsonObject detailsObject
                && detailsObject.values().get("cached_tokens") instanceof JsonNumber cachedNumber
                && cachedNumber.value() != null
                && cachedNumber.value().intValue() >= 0) {
            return cachedNumber.value().intValue();
        }
        return null;
    }

    static String normalizeBaseUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return DEFAULT_BASE_URL;
        }
        String trimmed = rawUrl.strip();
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
        for (Throwable current = ex; current != null; current = current.getCause()) {
            if (current instanceof LlmClientException clientException) {
                return clientException;
            }
            if (current instanceof OpenAIServiceException serviceException) {
                return mapServiceStatus(serviceException, ex);
            }
            if (HttpClientConfig.isTimeoutException(current)) {
                return new LlmClientException("llm_timeout", 0, "LLM request timed out", ex);
            }
        }
        return null;
    }

    private static LlmClientException mapServiceStatus(
            OpenAIServiceException serviceException, Throwable rootCause) {
        int statusCode = serviceException.statusCode();
        String requestId = extractRequestId(serviceException);
        return switch (statusCode) {
            case HTTP_UNAUTHORIZED, HTTP_FORBIDDEN -> new LlmClientException(
                    "llm_auth_failed", statusCode, "LLM auth failed", requestId, rootCause);
            case HTTP_TOO_MANY_REQUESTS -> new LlmClientException(
                    "llm_rate_limited", statusCode, "LLM rate limited", requestId, rootCause);
            default -> new LlmClientException(
                    "llm_provider_error", statusCode, "LLM HTTP " + statusCode, requestId, rootCause);
        };
    }

    private static String extractRequestId(OpenAIServiceException serviceException) {
        if (serviceException.headers() == null) {
            return null;
        }
        List<String> values = serviceException.headers().values(HEADER_REQUEST_ID);
        return values != null && !values.isEmpty() ? values.getFirst() : null;
    }

    static final class StreamAccumulator {

        private final LlmStreamListener listener;
        private final StringBuilder contentBuffer = new StringBuilder();
        private final StringBuilder reasoningBuffer = new StringBuilder();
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
            for (ToolCallAccumulator accumulator : toolAccumulators.values()) {
                mergedTools.add(new LlmToolCall(
                        accumulator.id.toString(),
                        accumulator.name.toString(),
                        accumulator.arguments.toString()));
            }
            LlmStreamResult result = new LlmStreamResult(
                    contentBuffer.toString(),
                    reasoningBuffer.toString(),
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
            String reasoningDelta = extractReasoningDelta(delta);
            if (reasoningDelta != null && !reasoningDelta.isEmpty()) {
                appendBounded(reasoningBuffer, reasoningDelta);
                listener.onReasoningDelta(reasoningDelta);
            }
        }

        private void acceptContentDelta(ChatCompletionChunk.Choice.Delta delta) {
            if (delta.content().isEmpty()) {
                return;
            }
            String contentDelta = delta.content().get();
            if (!contentDelta.isEmpty()) {
                appendBounded(contentBuffer, contentDelta);
                listener.onContentDelta(contentDelta);
            }
        }

        private void acceptToolCallDeltas(ChatCompletionChunk.Choice.Delta delta) {
            if (delta.toolCalls().isEmpty()) {
                return;
            }
            for (ChatCompletionChunk.Choice.Delta.ToolCall toolCall : delta.toolCalls().get()) {
                accumulateToolCall(toolCall);
            }
        }

        private void accumulateToolCall(ChatCompletionChunk.Choice.Delta.ToolCall toolCall) {
            int index = (int) toolCall.index();
            if (index < 0 || index >= MAX_TOOL_CALLS) {
                throw new LlmClientException("llm_protocol_error", "Tool call index out of bounds");
            }
            ToolCallAccumulator accumulator = toolAccumulators.computeIfAbsent(
                    index, ignored -> new ToolCallAccumulator());
            String idDelta = toolCall.id().orElse("");
            if (!idDelta.isEmpty()) {
                accumulator.id.append(idDelta);
            }
            String nameDelta = "";
            String argsDelta = "";
            if (toolCall.function().isPresent()) {
                var function = toolCall.function().get();
                nameDelta = function.name().orElse("");
                argsDelta = function.arguments().orElse("");
                appendToolFunctionDelta(accumulator, nameDelta, argsDelta);
            }
            listener.onToolCallDelta(index, idDelta, nameDelta, argsDelta);
        }

        private static void appendToolFunctionDelta(
                ToolCallAccumulator accumulator, String nameDelta, String argsDelta) {
            if (!nameDelta.isEmpty()) {
                accumulator.name.append(nameDelta);
            }
            if (!argsDelta.isEmpty()) {
                accumulator.argBytes += argsDelta.getBytes(StandardCharsets.UTF_8).length;
                if (accumulator.argBytes > MAX_TOOL_ARGUMENT_BYTES) {
                    throw new LlmClientException(
                            "llm_protocol_error", "Tool call arguments exceed byte limit");
                }
                accumulator.arguments.append(argsDelta);
            }
        }

        private static String extractReasoningDelta(ChatCompletionChunk.Choice.Delta delta) {
            Map<String, JsonValue> properties = delta._allProperties();
            for (String key : REASONING_DELTA_KEYS) {
                if (!(properties.get(key) instanceof JsonString jsonString)) {
                    continue;
                }
                String text = jsonString.value();
                if (text != null && !text.isEmpty()) {
                    return text;
                }
            }
            return null;
        }

        private static void appendBounded(StringBuilder buffer, String delta) {
            if (buffer.length() + delta.length() > MAX_ACCUMULATED_TEXT_CHARS) {
                throw new LlmClientException(
                        "llm_protocol_error", "Accumulated text exceeds limit");
            }
            buffer.append(delta);
        }
    }

    private static final class ToolCallAccumulator {
        final StringBuilder id = new StringBuilder();
        final StringBuilder name = new StringBuilder();
        final StringBuilder arguments = new StringBuilder();
        int argBytes;
    }
}
