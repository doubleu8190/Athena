package com.athena.llm.provider.protocol;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.AnthropicClientImpl;
import com.anthropic.core.ClientOptions;
import com.anthropic.core.JsonObject;
import com.anthropic.core.JsonString;
import com.anthropic.core.JsonValue;
import com.anthropic.core.RequestOptions;
import com.anthropic.core.http.Headers;
import com.anthropic.core.http.HttpClient;
import com.anthropic.core.http.HttpRequest;
import com.anthropic.core.http.HttpRequestBody;
import com.anthropic.core.http.HttpResponse;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageDeltaUsage;
import com.anthropic.models.messages.RawContentBlockDelta;
import com.anthropic.models.messages.RawContentBlockDeltaEvent;
import com.anthropic.models.messages.RawContentBlockStartEvent;
import com.anthropic.models.messages.RawMessageDeltaEvent;
import com.anthropic.models.messages.RawMessageStartEvent;
import com.anthropic.models.messages.RawMessageStreamEvent;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolChoiceAny;
import com.anthropic.models.messages.ToolChoiceAuto;
import com.anthropic.models.messages.ToolUseBlock;
import com.anthropic.models.messages.Usage;
import com.athena.common.execution.ExecutionControl;
import com.athena.config.HttpClientConfig;
import com.athena.llm.client.LlmClientException;
import com.athena.llm.client.LlmCompleteResult;
import com.athena.llm.client.LlmFinishReason;
import com.athena.llm.client.LlmRequest;
import com.athena.llm.client.LlmStreamListener;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmStreamWatchdog;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.client.LlmToolChoice;
import com.athena.llm.client.LlmUsage;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.provider.ProviderAuthScheme;
import com.athena.llm.provider.SafePublicDns;
import com.athena.llm.provider.StandardAnthropicDriver;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.stereotype.Component;

@Component
public class AnthropicMessagesAdapter implements LlmProtocolAdapter {

    public static final int DEFAULT_MAX_TOKENS = 4_096;
    public static final int MAX_STREAM_CHUNKS = 65_536;
    public static final int MAX_TOOL_CALLS = 8;
    public static final int MAX_TOOL_ARGUMENT_BYTES = 64 * 1024;
    public static final int MAX_ACCUMULATED_TEXT_CHARS = 2 * 1024 * 1024;

    private static final int MAX_CONNECT_TIMEOUT_SECONDS = 15;
    private static final int HTTP_UNAUTHORIZED = 401;
    private static final int HTTP_FORBIDDEN = 403;
    private static final int HTTP_TOO_MANY_REQUESTS = 429;

    private static final String DEFAULT_BASE_URL = "https://api.anthropic.com";
    private static final String VERSION_PATH_SUFFIX = "/v1";
    private static final String HEADER_API_KEY = "x-api-key";
    private static final String HEADER_AUTHORIZATION = "Authorization";
    private static final String HEADER_ANTHROPIC_VERSION = "anthropic-version";
    private static final String HEADER_REQUEST_ID = "request-id";
    private static final Set<String> RESERVED_HEADERS = Set.of(
            "authorization", "x-api-key", "content-type", "anthropic-version");
    private static final Set<String> METHODS_REQUIRING_BODY = Set.of("POST", "PUT", "PATCH");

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
    private final AnthropicMessageNormalizer normalizer;

    public AnthropicMessagesAdapter(
            OkHttpClient httpClient,
            SafePublicDns safePublicDns,
            LlmStreamWatchdog watchdog,
            ObjectMapper objectMapper) {
        this.safePublicDns = Objects.requireNonNull(safePublicDns, "safePublicDns must not be null");
        this.watchdog = Objects.requireNonNull(watchdog, "watchdog must not be null");
        this.normalizer = new AnthropicMessageNormalizer(
                Objects.requireNonNull(objectMapper, "objectMapper must not be null"));
        this.baseHttpClient = Objects.requireNonNull(httpClient, "httpClient must not be null")
                .newBuilder()
                .dns(this.safePublicDns)
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
    }

    @Override
    public LlmProtocol protocol() {
        return LlmProtocol.ANTHROPIC_MESSAGES;
    }

    @Override
    public LlmCompleteResult complete(
            RuntimeModelProfile runtime,
            LlmRequest request,
            ProviderAuthScheme authScheme,
            Map<String, String> extraHeaders,
            int timeoutSeconds) {
        try {
            AnthropicClient sdkClient = buildSdkClient(
                    runtime,
                    authScheme,
                    extraHeaders,
                    new TimeoutConfig(timeoutSeconds, timeoutSeconds),
                    null);
            MessageCreateParams params = buildParams(runtime, request);
            Message message = sdkClient.messages().create(params);
            String content = extractMessageText(message);
            LlmFinishReason finishReason = LlmFinishReason.fromAnthropic(
                    message.stopReason().map(StopReason::asString).orElse(null));
            LlmUsage usage = parseUsage(message.usage());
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
        AnthropicClient sdkClient = buildSdkClient(
                runtime,
                authScheme,
                extraHeaders,
                new TimeoutConfig(readTimeoutSeconds, totalTimeoutSeconds),
                abortState);
        MessageCreateParams params = buildParams(runtime, request);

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
            AnthropicClient sdkClient,
            MessageCreateParams params,
            LlmStreamListener listener,
            StreamAbortState abortState) {
        StreamAccumulator accumulator = new StreamAccumulator(listener);
        try (StreamResponse<RawMessageStreamEvent> streamResponse =
                sdkClient.messages().createStreaming(params)) {
            abortState.trackStream(streamResponse);
            abortState.checkNotAborted();
            Iterator<RawMessageStreamEvent> iterator = streamResponse.stream().iterator();
            while (iterator.hasNext()) {
                abortState.checkNotAborted();
                accumulator.acceptEvent(iterator.next());
            }
            abortState.checkNotAborted();
            return accumulator.toResult();
        }
    }

    private AnthropicClient buildSdkClient(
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
        ClientOptions options = ClientOptions.builder()
                .httpClient(new OkHttpAnthropicHttpClient(clientBuilder.build()))
                .baseUrl(baseUrl)
                .putHeader(HEADER_API_KEY, apiKey)
                .putHeader(HEADER_ANTHROPIC_VERSION, StandardAnthropicDriver.ANTHROPIC_VERSION)
                .maxRetries(0)
                .build();
        return new AnthropicClientImpl(options);
    }

    static Request rewriteAuthAndHeaders(
            Request original,
            ProviderAuthScheme authScheme,
            String apiKey,
            Map<String, String> extraHeaders) {
        Request.Builder requestBuilder = original.newBuilder();
        if (authScheme == ProviderAuthScheme.BEARER_TOKEN) {
            requestBuilder.removeHeader(HEADER_API_KEY)
                    .removeHeader(HEADER_AUTHORIZATION)
                    .header(HEADER_AUTHORIZATION, "Bearer " + apiKey);
        } else {
            requestBuilder.removeHeader(HEADER_AUTHORIZATION)
                    .removeHeader(HEADER_API_KEY)
                    .header(HEADER_API_KEY, apiKey);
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

    MessageCreateParams buildParams(RuntimeModelProfile runtime, LlmRequest request) {
        long maxTokens = resolveMaxTokens(runtime, request);
        MessageCreateParams.Builder paramsBuilder = MessageCreateParams.builder()
                .model(runtime.model())
                .maxTokens(maxTokens);
        applySamplingOptions(paramsBuilder, runtime, request);
        String systemPrompt = normalizer.buildSystemPrompt(request.messages(), request.responseFormat());
        normalizer.applySystemPrompt(paramsBuilder, systemPrompt);
        normalizer.applyMessages(paramsBuilder, request.messages());
        applyTools(paramsBuilder, request);
        return paramsBuilder.build();
    }

    private static long resolveMaxTokens(RuntimeModelProfile runtime, LlmRequest request) {
        if (request.maxTokens() != null && request.maxTokens() > 0) {
            return request.maxTokens();
        }
        if (runtime.maxOutputTokens() > 0) {
            return runtime.maxOutputTokens();
        }
        return DEFAULT_MAX_TOKENS;
    }

    private static void applySamplingOptions(
            MessageCreateParams.Builder paramsBuilder, RuntimeModelProfile runtime, LlmRequest request) {
        Double effectiveTemp = request.temperature() != null ? request.temperature() : runtime.temperature();
        if (effectiveTemp != null) {
            double clamped = Math.max(0.0, Math.min(1.0, effectiveTemp));
            paramsBuilder.putAdditionalBodyProperty("temperature", JsonValue.from(clamped));
        } else if (request.topP() != null) {
            paramsBuilder.putAdditionalBodyProperty("top_p", JsonValue.from(request.topP()));
        }
    }

    private void applyTools(MessageCreateParams.Builder paramsBuilder, LlmRequest request) {
        if (request.tools() == null || request.tools().isEmpty() || request.toolChoice() == LlmToolChoice.NONE) {
            return;
        }
        for (Tool tool : normalizer.buildTools(request.tools())) {
            paramsBuilder.addTool(tool);
        }
        boolean disableParallel = Boolean.FALSE.equals(request.parallelToolCalls());
        if (request.toolChoice() == LlmToolChoice.REQUIRED) {
            ToolChoiceAny.Builder anyBuilder = ToolChoiceAny.builder();
            if (disableParallel) {
                anyBuilder.disableParallelToolUse(true);
            }
            paramsBuilder.toolChoice(anyBuilder.build());
        } else if (request.toolChoice() == LlmToolChoice.AUTO || disableParallel) {
            ToolChoiceAuto.Builder autoBuilder = ToolChoiceAuto.builder();
            if (disableParallel) {
                autoBuilder.disableParallelToolUse(true);
            }
            paramsBuilder.toolChoice(autoBuilder.build());
        }
    }

    private static String extractMessageText(Message message) {
        StringBuilder buffer = new StringBuilder();
        for (ContentBlock block : message.content()) {
            if (block.isText()) {
                buffer.append(block.asText().text());
            }
        }
        return buffer.toString();
    }

    static LlmUsage parseUsage(Usage usage) {
        if (usage == null) {
            return null;
        }
        long baseInput = usage.inputTokens();
        long cacheCreate = usage.cacheCreationInputTokens().orElse(0L);
        long cacheRead = usage.cacheReadInputTokens().orElse(0L);
        long totalInput = baseInput + cacheCreate + cacheRead;
        long output = usage.outputTokens();
        return new LlmUsage(
                (int) totalInput,
                (int) output,
                (int) (totalInput + output),
                (int) cacheRead);
    }

    static String normalizeBaseUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return DEFAULT_BASE_URL;
        }
        String trimmed = rawUrl.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.endsWith(VERSION_PATH_SUFFIX)) {
            trimmed = trimmed.substring(0, trimmed.length() - VERSION_PATH_SUFFIX.length());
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
            if (current instanceof AnthropicServiceException serviceException) {
                return mapServiceStatus(serviceException, ex);
            }
            if (HttpClientConfig.isTimeoutException(current)) {
                return new LlmClientException("llm_timeout", 0, "LLM request timed out", ex);
            }
        }
        return null;
    }

    private static LlmClientException mapServiceStatus(
            AnthropicServiceException serviceException, Throwable rootCause) {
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

    private static String extractRequestId(AnthropicServiceException serviceException) {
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
        private final Map<Long, Integer> blockIndexToToolOrdinal = new HashMap<>();
        private final Map<Integer, ToolCallAccumulator> toolAccumulators = new TreeMap<>();
        private LlmFinishReason finishReason = LlmFinishReason.UNKNOWN;
        private long baseInputTokens;
        private long cacheCreationInputTokens;
        private long cacheReadInputTokens;
        private long outputTokens;
        private boolean hasUsage;
        private int chunkCount;
        private int nextToolOrdinal;

        StreamAccumulator(LlmStreamListener listener) {
            this.listener = listener != null ? listener : new LlmStreamListener() {
            };
        }

        void acceptEvent(RawMessageStreamEvent event) {
            if (++chunkCount > MAX_STREAM_CHUNKS) {
                throw new LlmClientException("llm_protocol_error", "Stream chunk limit exceeded");
            }
            if (event.isMessageStart()) {
                handleMessageStart(event.asMessageStart());
            } else if (event.isContentBlockStart()) {
                handleContentBlockStart(event.asContentBlockStart());
            } else if (event.isContentBlockDelta()) {
                handleContentBlockDelta(event.asContentBlockDelta());
            } else if (event.isMessageDelta()) {
                handleMessageDelta(event.asMessageDelta());
            } else {
                checkInlineErrorEvent(event);
            }
        }

        private static void checkInlineErrorEvent(RawMessageStreamEvent event) {
            if (!(event._json().orElse(null) instanceof JsonObject jsonObject)) {
                return;
            }
            if (jsonObject.values().containsKey("error")) {
                throw new LlmClientException(
                        "llm_provider_error", "Upstream Anthropic stream error");
            }
            if (jsonObject.values().get("type") instanceof JsonString typeString
                    && "error".equals(typeString.value())) {
                throw new LlmClientException(
                        "llm_provider_error", "Upstream Anthropic stream error");
            }
        }

        LlmStreamResult toResult() {
            List<LlmToolCall> mergedTools = new ArrayList<>(toolAccumulators.size());
            for (ToolCallAccumulator accumulator : toolAccumulators.values()) {
                String rawArgs = accumulator.arguments.toString();
                String normalizedArgs = rawArgs.isBlank() ? "{}" : rawArgs;
                mergedTools.add(new LlmToolCall(accumulator.id, accumulator.name, normalizedArgs));
            }
            LlmStreamResult result = new LlmStreamResult(
                    contentBuffer.toString(),
                    reasoningBuffer.toString(),
                    List.copyOf(mergedTools),
                    finishReason,
                    buildUsage());
            listener.onCompleted(result);
            return result;
        }

        private void handleMessageStart(RawMessageStartEvent startEvent) {
            Message message = startEvent.message();
            if (message == null || message.usage() == null) {
                return;
            }
            Usage usage = message.usage();
            baseInputTokens = usage.inputTokens();
            cacheCreationInputTokens = usage.cacheCreationInputTokens().orElse(0L);
            cacheReadInputTokens = usage.cacheReadInputTokens().orElse(0L);
            outputTokens = usage.outputTokens();
            hasUsage = true;
        }

        private void handleContentBlockStart(RawContentBlockStartEvent startEvent) {
            RawContentBlockStartEvent.ContentBlock block = startEvent.contentBlock();
            if (block == null || !block.isToolUse()) {
                return;
            }
            if (nextToolOrdinal >= MAX_TOOL_CALLS) {
                throw new LlmClientException(
                        "llm_protocol_error", "Tool call count exceeds limit");
            }
            ToolUseBlock toolUse = block.asToolUse();
            int ordinal = nextToolOrdinal++;
            blockIndexToToolOrdinal.put(startEvent.index(), ordinal);
            toolAccumulators.put(ordinal, new ToolCallAccumulator(toolUse.id(), toolUse.name()));
            listener.onToolCallDelta(ordinal, toolUse.id(), toolUse.name(), "");
        }

        private void handleContentBlockDelta(RawContentBlockDeltaEvent deltaEvent) {
            RawContentBlockDelta delta = deltaEvent.delta();
            if (delta == null) {
                return;
            }
            if (delta.isText()) {
                appendTextDelta(delta.asText().text());
            } else if (delta.isThinking()) {
                appendThinkingDelta(delta.asThinking().thinking());
            } else if (delta.isInputJson()) {
                appendToolInputJsonDelta(deltaEvent.index(), delta.asInputJson().partialJson());
            }
        }

        private void appendTextDelta(String text) {
            if (text == null || text.isEmpty()) {
                return;
            }
            appendBounded(contentBuffer, text);
            listener.onContentDelta(text);
        }

        private void appendThinkingDelta(String thinking) {
            if (thinking == null || thinking.isEmpty()) {
                return;
            }
            appendBounded(reasoningBuffer, thinking);
            listener.onReasoningDelta(thinking);
        }

        private void appendToolInputJsonDelta(long blockIndex, String partialJson) {
            Integer ordinal = blockIndexToToolOrdinal.get(blockIndex);
            if (ordinal == null || partialJson == null || partialJson.isEmpty()) {
                return;
            }
            ToolCallAccumulator accumulator = toolAccumulators.get(ordinal);
            if (accumulator == null) {
                return;
            }
            accumulator.argBytes += partialJson.getBytes(StandardCharsets.UTF_8).length;
            if (accumulator.argBytes > MAX_TOOL_ARGUMENT_BYTES) {
                throw new LlmClientException(
                        "llm_protocol_error", "Tool call arguments exceed byte limit");
            }
            accumulator.arguments.append(partialJson);
            listener.onToolCallDelta(ordinal, "", "", partialJson);
        }

        private void handleMessageDelta(RawMessageDeltaEvent deltaEvent) {
            if (deltaEvent.delta() != null && deltaEvent.delta().stopReason().isPresent()) {
                finishReason = LlmFinishReason.fromAnthropic(
                        deltaEvent.delta().stopReason().get().asString());
            }
            MessageDeltaUsage usage = deltaEvent.usage();
            if (usage == null) {
                return;
            }
            usage.inputTokens().ifPresent(value -> baseInputTokens = value);
            usage.cacheCreationInputTokens().ifPresent(value -> cacheCreationInputTokens = value);
            usage.cacheReadInputTokens().ifPresent(value -> cacheReadInputTokens = value);
            outputTokens = usage.outputTokens();
            hasUsage = true;
        }

        private LlmUsage buildUsage() {
            if (!hasUsage) {
                return null;
            }
            long totalInput = baseInputTokens + cacheCreationInputTokens + cacheReadInputTokens;
            return new LlmUsage(
                    (int) totalInput,
                    (int) outputTokens,
                    (int) (totalInput + outputTokens),
                    (int) cacheReadInputTokens);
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
        final String id;
        final String name;
        final StringBuilder arguments = new StringBuilder();
        int argBytes;

        ToolCallAccumulator(String id, String name) {
            this.id = id != null ? id : "";
            this.name = name != null ? name : "";
        }
    }

    private static final class OkHttpAnthropicHttpClient implements HttpClient {

        private final OkHttpClient okHttpClient;

        OkHttpAnthropicHttpClient(OkHttpClient okHttpClient) {
            this.okHttpClient = okHttpClient;
        }

        @Override
        public HttpResponse execute(HttpRequest request, RequestOptions requestOptions) {
            try {
                Request okHttpRequest = toOkHttpRequest(request);
                Response okHttpResponse = okHttpClient.newCall(okHttpRequest).execute();
                return toSdkResponse(okHttpResponse);
            } catch (IOException ex) {
                throw new AnthropicIoException("Anthropic HTTP request failed", ex);
            }
        }

        @Override
        public CompletableFuture<HttpResponse> executeAsync(
                HttpRequest request, RequestOptions requestOptions) {
            return CompletableFuture.supplyAsync(() -> execute(request, requestOptions));
        }

        @Override
        public void close() {
            // 共享 Spring OkHttpClient 连接池，不在此处关闭全局池
        }

        private static Request toOkHttpRequest(HttpRequest request) throws IOException {
            Request.Builder requestBuilder = new Request.Builder().url(request.url());
            Headers headers = request.headers();
            if (headers != null) {
                for (String name : headers.names()) {
                    for (String value : headers.values(name)) {
                        requestBuilder.addHeader(name, value);
                    }
                }
            }
            String method = request.method().name();
            RequestBody body = toOkHttpBody(request.body().orElse(null), method);
            requestBuilder.method(method, body);
            return requestBuilder.build();
        }

        private static RequestBody toOkHttpBody(HttpRequestBody sdkBody, String method)
                throws IOException {
            if (sdkBody == null) {
                return METHODS_REQUIRING_BODY.contains(method)
                        ? RequestBody.create(new byte[0], null)
                        : null;
            }
            ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
            sdkBody.writeTo(outputStream);
            String contentType = sdkBody.contentType();
            MediaType mediaType = contentType != null && !contentType.isBlank()
                    ? MediaType.parse(contentType)
                    : null;
            return RequestBody.create(outputStream.toByteArray(), mediaType);
        }

        private static HttpResponse toSdkResponse(Response okHttpResponse) {
            Headers.Builder headersBuilder = Headers.builder();
            for (String name : okHttpResponse.headers().names()) {
                headersBuilder.put(name, okHttpResponse.headers().values(name));
            }
            Headers sdkHeaders = headersBuilder.build();
            int statusCode = okHttpResponse.code();
            ResponseBody responseBody = okHttpResponse.body();
            InputStream stream = responseBody != null
                    ? responseBody.byteStream()
                    : new ByteArrayInputStream(new byte[0]);
            return new HttpResponse() {
                @Override
                public int statusCode() {
                    return statusCode;
                }

                @Override
                public Headers headers() {
                    return sdkHeaders;
                }

                @Override
                public InputStream body() {
                    return stream;
                }

                @Override
                public void close() {
                    okHttpResponse.close();
                }
            };
        }
    }
}
