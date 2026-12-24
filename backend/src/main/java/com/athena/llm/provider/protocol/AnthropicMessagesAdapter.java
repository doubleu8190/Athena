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
import com.athena.config.HttpClientConfig;
import com.athena.common.execution.ExecutionControl;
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
import java.util.Map;
import java.util.Objects;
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

/**
 * Anthropic Messages 协议适配器（基于官方 com.anthropic:anthropic-java SDK）。
 */
@Component
public class AnthropicMessagesAdapter implements LlmProtocolAdapter {

    public static final int DEFAULT_MAX_TOKENS = 4_096;
    public static final int MAX_STREAM_CHUNKS = 65_536;
    public static final int MAX_TOOL_CALLS = 8;
    public static final int MAX_TOOL_ARGUMENT_BYTES = 64 * 1024;
    public static final int MAX_ACCUMULATED_TEXT_CHARS = 2 * 1024 * 1024;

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
                    timeoutSeconds,
                    timeoutSeconds,
                    null,
                    null,
                    null);
            MessageCreateParams params = buildParams(runtime, request);
            Message message = sdkClient.messages().create(params);
            String content = extractMessageText(message);
            LlmFinishReason finishReason = LlmFinishReason.fromAnthropic(
                    message.stopReason().map(StopReason::asString).orElse(null));
            LlmUsage usage = parseUsage(message.usage());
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
            ExecutionControl control) {
        ExecutionControl effectiveControl = control != null ? control : ExecutionControl.NONE;
        if (effectiveControl.isCancelled()) {
            throw new LlmClientException("llm_cancelled", "LLM stream cancelled");
        }
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean totalTimedOut = new AtomicBoolean(false);
        AtomicReference<Call> activeCallRef = new AtomicReference<>();
        AtomicReference<AutoCloseable> activeStreamRef = new AtomicReference<>();

        AnthropicClient sdkClient = buildSdkClient(
                runtime,
                authScheme,
                extraHeaders,
                readTimeoutSeconds,
                totalTimeoutSeconds,
                activeCallRef,
                cancelled,
                totalTimedOut);
        MessageCreateParams params = buildParams(runtime, request);

        ScheduledFuture<?> totalTimeoutFuture = watchdog.scheduleTotalTimeout(
                totalTimeoutSeconds, totalTimedOut, activeCallRef, activeStreamRef);
        try (AutoCloseable cancelGuard = effectiveControl.bind(() -> {
            cancelled.set(true);
            watchdog.abortActiveStream(activeCallRef, activeStreamRef);
        })) {
            return consumeStream(
                    sdkClient, params, listener, cancelled, totalTimedOut, activeStreamRef);
        } catch (LlmClientException e) {
            throw e;
        } catch (Exception e) {
            throw mapSdkException(e, cancelled.get(), totalTimedOut.get());
        } finally {
            watchdog.cancelFutureSafely(totalTimeoutFuture);
        }
    }

    private LlmStreamResult consumeStream(
            AnthropicClient sdkClient,
            MessageCreateParams params,
            LlmStreamListener listener,
            AtomicBoolean cancelled,
            AtomicBoolean totalTimedOut,
            AtomicReference<AutoCloseable> activeStreamRef) {
        StreamAccumulator accumulator = new StreamAccumulator(listener);
        try (StreamResponse<RawMessageStreamEvent> streamResponse =
                sdkClient.messages().createStreaming(params)) {
            activeStreamRef.set(streamResponse);
            checkAbortState(cancelled, totalTimedOut);
            Iterator<RawMessageStreamEvent> it = streamResponse.stream().iterator();
            while (it.hasNext()) {
                checkAbortState(cancelled, totalTimedOut);
                accumulator.acceptEvent(it.next());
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

    private AnthropicClient buildSdkClient(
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
        ClientOptions options = ClientOptions.builder()
                .httpClient(new OkHttpAnthropicHttpClient(clientBuilder.build()))
                .baseUrl(baseUrl)
                .putHeader("x-api-key", apiKey)
                .putHeader("anthropic-version", StandardAnthropicDriver.ANTHROPIC_VERSION)
                .maxRetries(0)
                .build();
        return new AnthropicClientImpl(options);
    }

    static Request rewriteAuthAndHeaders(
            Request original,
            ProviderAuthScheme authScheme,
            String apiKey,
            Map<String, String> extraHeaders) {
        Request.Builder rb = original.newBuilder();
        if (authScheme == ProviderAuthScheme.BEARER_TOKEN) {
            rb.removeHeader("x-api-key")
                    .removeHeader("Authorization")
                    .header("Authorization", "Bearer " + apiKey);
        } else {
            rb.removeHeader("Authorization")
                    .removeHeader("x-api-key")
                    .header("x-api-key", apiKey);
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
                        || "content-type".equalsIgnoreCase(k)
                        || "anthropic-version".equalsIgnoreCase(k)) {
                    continue;
                }
                rb.header(k.strip(), v.strip());
            }
        }
        return rb.build();
    }

    MessageCreateParams buildParams(RuntimeModelProfile runtime, LlmRequest req) {
        long maxTokens = resolveMaxTokens(runtime, req);
        MessageCreateParams.Builder b = MessageCreateParams.builder()
                .model(runtime.model())
                .maxTokens(maxTokens);
        applySamplingOptions(b, runtime, req);
        String systemPrompt = normalizer.buildSystemPrompt(req.messages(), req.responseFormat());
        normalizer.applySystemPrompt(b, systemPrompt);
        normalizer.applyMessages(b, req.messages());
        applyTools(b, req);
        return b.build();
    }

    private static long resolveMaxTokens(RuntimeModelProfile runtime, LlmRequest req) {
        if (req.maxTokens() != null && req.maxTokens() > 0) {
            return req.maxTokens();
        }
        if (runtime.maxOutputTokens() > 0) {
            return runtime.maxOutputTokens();
        }
        return DEFAULT_MAX_TOKENS;
    }

    private static void applySamplingOptions(
            MessageCreateParams.Builder b, RuntimeModelProfile runtime, LlmRequest req) {
        Double effectiveTemp = req.temperature() != null ? req.temperature() : runtime.temperature();
        if (effectiveTemp != null) {
            double clamped = Math.max(0.0, Math.min(1.0, effectiveTemp));
            b.putAdditionalBodyProperty("temperature", JsonValue.from(clamped));
        } else if (req.topP() != null) {
            b.putAdditionalBodyProperty("top_p", JsonValue.from(req.topP()));
        }
    }

    private void applyTools(MessageCreateParams.Builder b, LlmRequest req) {
        if (req.tools() == null || req.tools().isEmpty() || req.toolChoice() == LlmToolChoice.NONE) {
            return;
        }
        List<Tool> tools = normalizer.buildTools(req.tools());
        for (Tool tool : tools) {
            b.addTool(tool);
        }
        boolean disableParallel = Boolean.FALSE.equals(req.parallelToolCalls());
        if (req.toolChoice() == LlmToolChoice.REQUIRED) {
            ToolChoiceAny.Builder anyBuilder = ToolChoiceAny.builder();
            if (disableParallel) {
                anyBuilder.disableParallelToolUse(true);
            }
            b.toolChoice(anyBuilder.build());
        } else if (req.toolChoice() == LlmToolChoice.AUTO || disableParallel) {
            ToolChoiceAuto.Builder autoBuilder = ToolChoiceAuto.builder();
            if (disableParallel) {
                autoBuilder.disableParallelToolUse(true);
            }
            b.toolChoice(autoBuilder.build());
        }
    }

    private static String extractMessageText(Message message) {
        StringBuilder sb = new StringBuilder();
        for (ContentBlock block : message.content()) {
            if (block.isText()) {
                sb.append(block.asText().text());
            }
        }
        return sb.toString();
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

    static String normalizeBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return "https://api.anthropic.com";
        }
        String trimmed = raw.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.endsWith("/v1")) {
            trimmed = trimmed.substring(0, trimmed.length() - "/v1".length());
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
            if (cur instanceof AnthropicServiceException svc) {
                return mapServiceStatus(svc, ex);
            }
            if (HttpClientConfig.isTimeoutException(cur)) {
                return new LlmClientException("llm_timeout", 0, "LLM request timed out", ex);
            }
        }
        return null;
    }

    private static LlmClientException mapServiceStatus(AnthropicServiceException svc, Throwable ex) {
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

    private static String extractRequestId(AnthropicServiceException svc) {
        if (svc.headers() == null) {
            return null;
        }
        List<String> values = svc.headers().values("request-id");
        if (values != null && !values.isEmpty()) {
            return values.get(0);
        }
        return null;
    }

    static final class StreamAccumulator {

        private final LlmStreamListener listener;
        private final StringBuilder contentBuf = new StringBuilder();
        private final StringBuilder reasoningBuf = new StringBuilder();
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
            if (!(event._json().orElse(null) instanceof JsonObject obj)) {
                return;
            }
            if (obj.values().containsKey("error")) {
                throw new LlmClientException(
                        "llm_provider_error", "Upstream Anthropic stream error");
            }
            if (obj.values().get("type") instanceof JsonString typeStr
                    && "error".equals(typeStr.value())) {
                throw new LlmClientException(
                        "llm_provider_error", "Upstream Anthropic stream error");
            }
        }

        LlmStreamResult toResult() {
            List<LlmToolCall> mergedTools = new ArrayList<>(toolAccumulators.size());
            for (ToolCallAccumulator acc : toolAccumulators.values()) {
                String args = acc.arguments.toString();
                String normalizedArgs = args.isBlank() ? "{}" : args;
                mergedTools.add(new LlmToolCall(acc.id, acc.name, normalizedArgs));
            }
            LlmUsage usage = buildUsage();
            LlmStreamResult result = new LlmStreamResult(
                    contentBuf.toString(),
                    reasoningBuf.toString(),
                    List.copyOf(mergedTools),
                    finishReason,
                    usage);
            listener.onCompleted(result);
            return result;
        }

        private void handleMessageStart(RawMessageStartEvent startEvent) {
            Message msg = startEvent.message();
            if (msg != null && msg.usage() != null) {
                Usage u = msg.usage();
                baseInputTokens = u.inputTokens();
                cacheCreationInputTokens = u.cacheCreationInputTokens().orElse(0L);
                cacheReadInputTokens = u.cacheReadInputTokens().orElse(0L);
                outputTokens = u.outputTokens();
                hasUsage = true;
            }
        }

        private void handleContentBlockStart(RawContentBlockStartEvent startEvent) {
            RawContentBlockStartEvent.ContentBlock block = startEvent.contentBlock();
            if (block != null && block.isToolUse()) {
                if (nextToolOrdinal >= MAX_TOOL_CALLS) {
                    throw new LlmClientException(
                            "llm_protocol_error", "Tool call count exceeds limit");
                }
                ToolUseBlock toolUse = block.asToolUse();
                int ordinal = nextToolOrdinal++;
                blockIndexToToolOrdinal.put(startEvent.index(), ordinal);
                ToolCallAccumulator acc = new ToolCallAccumulator(toolUse.id(), toolUse.name());
                toolAccumulators.put(ordinal, acc);
                listener.onToolCallDelta(ordinal, toolUse.id(), toolUse.name(), "");
            }
        }

        private void handleContentBlockDelta(RawContentBlockDeltaEvent deltaEvent) {
            RawContentBlockDelta delta = deltaEvent.delta();
            if (delta == null) {
                return;
            }
            if (delta.isText()) {
                String text = delta.asText().text();
                if (text != null && !text.isEmpty()) {
                    appendBounded(contentBuf, text);
                    listener.onContentDelta(text);
                }
            } else if (delta.isThinking()) {
                String thinking = delta.asThinking().thinking();
                if (thinking != null && !thinking.isEmpty()) {
                    appendBounded(reasoningBuf, thinking);
                    listener.onReasoningDelta(thinking);
                }
            } else if (delta.isInputJson()) {
                String partial = delta.asInputJson().partialJson();
                Integer ordinal = blockIndexToToolOrdinal.get(deltaEvent.index());
                if (ordinal != null && partial != null && !partial.isEmpty()) {
                    ToolCallAccumulator acc = toolAccumulators.get(ordinal);
                    if (acc != null) {
                        acc.argBytes += partial.getBytes(StandardCharsets.UTF_8).length;
                        if (acc.argBytes > MAX_TOOL_ARGUMENT_BYTES) {
                            throw new LlmClientException(
                                    "llm_protocol_error", "Tool call arguments exceed byte limit");
                        }
                        acc.arguments.append(partial);
                        listener.onToolCallDelta(ordinal, "", "", partial);
                    }
                }
            }
        }

        private void handleMessageDelta(RawMessageDeltaEvent deltaEvent) {
            if (deltaEvent.delta() != null && deltaEvent.delta().stopReason().isPresent()) {
                finishReason = LlmFinishReason.fromAnthropic(
                        deltaEvent.delta().stopReason().get().asString());
            }
            MessageDeltaUsage u = deltaEvent.usage();
            if (u != null) {
                u.inputTokens().ifPresent(v -> baseInputTokens = v);
                u.cacheCreationInputTokens().ifPresent(v -> cacheCreationInputTokens = v);
                u.cacheReadInputTokens().ifPresent(v -> cacheReadInputTokens = v);
                outputTokens = u.outputTokens();
                hasUsage = true;
            }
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

        private static void appendBounded(StringBuilder sb, String delta) {
            if (sb.length() + delta.length() > MAX_ACCUMULATED_TEXT_CHARS) {
                throw new LlmClientException(
                        "llm_protocol_error", "Accumulated text exceeds limit");
            }
            sb.append(delta);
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
                Request okReq = toOkHttpRequest(request);
                Response okRes = okHttpClient.newCall(okReq).execute();
                return toSdkResponse(okRes);
            } catch (IOException e) {
                throw new AnthropicIoException("Anthropic HTTP request failed", e);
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
            Request.Builder rb = new Request.Builder().url(request.url());
            Headers headers = request.headers();
            if (headers != null) {
                for (String name : headers.names()) {
                    for (String value : headers.values(name)) {
                        rb.addHeader(name, value);
                    }
                }
            }
            String method = request.method().name();
            RequestBody body = toOkHttpBody(request.body().orElse(null), method);
            rb.method(method, body);
            return rb.build();
        }

        private static RequestBody toOkHttpBody(HttpRequestBody sdkBody, String method)
                throws IOException {
            if (sdkBody == null) {
                if ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method)) {
                    return RequestBody.create(new byte[0], null);
                }
                return null;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            sdkBody.writeTo(baos);
            String ct = sdkBody.contentType();
            MediaType mediaType = ct != null && !ct.isBlank() ? MediaType.parse(ct) : null;
            return RequestBody.create(baos.toByteArray(), mediaType);
        }

        private static HttpResponse toSdkResponse(Response okRes) {
            Headers.Builder hb = Headers.builder();
            for (String name : okRes.headers().names()) {
                hb.put(name, okRes.headers().values(name));
            }
            Headers sdkHeaders = hb.build();
            int code = okRes.code();
            ResponseBody resBody = okRes.body();
            InputStream stream = resBody != null
                    ? resBody.byteStream()
                    : new ByteArrayInputStream(new byte[0]);
            return new HttpResponse() {
                @Override
                public int statusCode() {
                    return code;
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
                    okRes.close();
                }
            };
        }
    }
}
