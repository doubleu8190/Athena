package com.athena.llm.client;

import com.athena.config.HttpClientConfig;
import com.athena.config.JacksonConfig;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.ProtocolException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.sse.EventSource;
import okhttp3.sse.EventSourceListener;
import okhttp3.sse.EventSources;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 基于 OkHttp + okhttp-sse 的 OpenAI 兼容 Chat Completions 流式与非流式客户端。
 */
@Component
public class OpenAiStreamingClient {

    public static final int MAX_STREAM_CHUNKS = 65_536;
    public static final int MAX_TOOL_CALLS = 8;
    public static final int MAX_TOOL_ARGUMENT_BYTES = 64 * 1024;
    public static final Duration DEFAULT_CANCEL_POLL_INTERVAL = Duration.ofSeconds(1);
    public static final int MAX_EVENT_BYTES = 1024 * 1024;
    public static final int MAX_ACCUMULATED_TEXT_CHARS = 2 * 1024 * 1024;

    private final OkHttpClient httpClient;
    private final ObjectMapper objectMapper;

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
        this.objectMapper =
                objectMapper != null ? objectMapper : JacksonConfig.sharedSnakeCaseMapper();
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
            Integer totalTimeoutSeconds) {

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

    public record CompleteResult(
            String content,
            String finishReason,
            UsageInfo usage) {}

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
        Request httpRequest = buildPostRequest(runtime, request, false, "application/json");

        // 派生单次请求超时配置，复用共享连接池与调度器
        OkHttpClient callClient =
                httpClient
                        .newBuilder()
                        .connectTimeout(Duration.ofSeconds(Math.min(15, timeoutSec)))
                        .readTimeout(Duration.ofSeconds(timeoutSec))
                        .callTimeout(Duration.ofSeconds(timeoutSec))
                        .build();

        String rawBody;
        try (Response response = callClient.newCall(httpRequest).execute()) {
            if (!response.isSuccessful()) {
                throw mapHttpError(response.code());
            }
            ResponseBody responseBody = response.body();
            rawBody = responseBody != null ? responseBody.string() : "";
        } catch (LlmClientException e) {
            throw e;
        } catch (IOException e) {
            if (Thread.currentThread().isInterrupted()) {
                throw new LlmClientException("llm_interrupted", 0, "LLM request interrupted", e);
            }
            if (HttpClientConfig.isTimeoutException(e)) {
                throw new LlmClientException("llm_timeout", 0, "LLM request timed out", e);
            }
            throw new LlmClientException("llm_provider_error", 0, "LLM transport error", e);
        }

        try {
            JsonNode root = objectMapper.readTree(rawBody);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                throw new LlmClientException("llm_protocol_error", "Missing choices in response");
            }
            JsonNode first = choices.get(0);
            String finishReason = textOrNull(first.get("finish_reason"));
            JsonNode messageNode = first.path("message");
            String content = extractMessageContent(messageNode);
            UsageInfo usage = parseUsage(root.get("usage"));
            return new CompleteResult(content, finishReason, usage);
        } catch (LlmClientException e) {
            throw e;
        } catch (Exception e) {
            throw new LlmClientException("llm_protocol_error", 0, "Invalid LLM response JSON", e);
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
     * 并由调用方线程定期轮询取消信号，命中取消时立刻终止 SSE 连接并停止后续回调。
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
        // 发起 HTTP 请求前先快速检查是否已处于取消态，避免无效请求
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
        totalTimeoutSec = Math.max(1, totalTimeoutSec);

        int readTimeoutSec;
        if (request.timeoutSeconds() != null && request.timeoutSeconds() > 0) {
            readTimeoutSec =
                    Math.min(
                            request.timeoutSeconds(),
                            Math.min(modelProfile.requestTimeoutSeconds(), totalTimeoutSec));
        } else {
            readTimeoutSec = Math.min(modelProfile.requestTimeoutSeconds(), totalTimeoutSec);
        }
        readTimeoutSec = Math.max(1, readTimeoutSec);

        Request httpRequest = buildPostRequest(modelProfile, request, true, "text/event-stream");

        // readTimeout 控制流内单块空闲等待上限，callTimeout 控制握手及总超时上限
        OkHttpClient callClient =
                httpClient
                        .newBuilder()
                        .connectTimeout(Duration.ofSeconds(Math.min(15, readTimeoutSec)))
                        .readTimeout(Duration.ofSeconds(readTimeoutSec))
                        .callTimeout(Duration.ofSeconds(totalTimeoutSec))
                        .build();

        CompletableFuture<StreamResult> completion = new CompletableFuture<>();
        AtomicBoolean terminated = new AtomicBoolean(false);
        AtomicBoolean opened = new AtomicBoolean(false);
        Object stateLock = new Object();

        StringBuilder contentBuf = new StringBuilder();
        StringBuilder reasoningBuf = new StringBuilder();
        TreeMap<Integer, ToolCallAccumulator> toolAccumulators = new TreeMap<>();

        EventSourceListener sseListener =
                new EventSourceListener() {
                    private String finishReason = null;
                    private UsageInfo usage = new UsageInfo(null, null, null);
                    private int chunks = 0;

                    @Override
                    public void onOpen(EventSource eventSource, Response response) {
                        opened.set(true);
                    }

                    @Override
                    public void onEvent(
                            EventSource eventSource, String id, String type, String data) {
                        boolean shouldCancelAfterDone = false;
                        boolean shouldCancelOnError = false;
                        synchronized (stateLock) {
                            if (terminated.get() || completion.isDone()) {
                                return;
                            }
                            if (data == null) {
                                return;
                            }
                            try {
                                if (data.getBytes(StandardCharsets.UTF_8).length > MAX_EVENT_BYTES) {
                                    throw new LlmClientException(
                                            "llm_protocol_error", "SSE event exceeds limit");
                                }
                                String eventData = data.trim();
                                if (eventData.isEmpty()) {
                                    return;
                                }
                                if ("[DONE]".equals(eventData)) {
                                    shouldCancelAfterDone = completeStreamIfActive();
                                } else {
                                    chunks++;
                                    if (chunks > MAX_STREAM_CHUNKS) {
                                        throw new LlmClientException(
                                                "llm_protocol_error", "Too many stream chunks");
                                    }
                                    JsonNode chunkNode = objectMapper.readTree(eventData);
                                    if (chunkNode.has("error") && !chunkNode.get("error").isNull()) {
                                        throw new LlmClientException(
                                                "llm_provider_error", "Provider error in stream");
                                    }
                                    if (chunkNode.has("usage") && !chunkNode.get("usage").isNull()) {
                                        usage = parseUsage(chunkNode.get("usage"));
                                    }
                                    String fr =
                                            processStreamChoices(
                                                    chunkNode,
                                                    contentBuf,
                                                    reasoningBuf,
                                                    toolAccumulators,
                                                    listener);
                                    if (fr != null) {
                                        finishReason = fr;
                                    }
                                    if (contentBuf.length() + reasoningBuf.length()
                                            > MAX_ACCUMULATED_TEXT_CHARS) {
                                        throw new LlmClientException(
                                                "llm_protocol_error",
                                                "Accumulated stream text exceeds limit");
                                    }
                                }
                            } catch (Exception e) {
                                LlmClientException wrapped = wrapStreamEventException(e);
                                if (terminated.compareAndSet(false, true)) {
                                    completion.completeExceptionally(wrapped);
                                    shouldCancelOnError = true;
                                }
                            }
                        }
                        if (shouldCancelAfterDone || shouldCancelOnError) {
                            eventSource.cancel();
                        }
                    }

                    @Override
                    public void onClosed(EventSource eventSource) {
                        synchronized (stateLock) {
                            // 兼容部分未发送 [DONE] 便直接关闭流的上游网关
                            completeStreamIfActive();
                        }
                    }

                    private boolean completeStreamIfActive() {
                        if (!terminated.compareAndSet(false, true)) {
                            return false;
                        }
                        StreamResult result =
                                buildStreamResult(
                                        contentBuf,
                                        reasoningBuf,
                                        toolAccumulators,
                                        finishReason,
                                        usage);
                        completion.complete(result);
                        return true;
                    }

                    @Override
                    public void onFailure(
                            EventSource eventSource, Throwable t, Response response) {
                        // 仅允许首次终结路径写入结果，屏蔽主动 cancel() 或 [DONE] 后的冗余回调
                        if (!terminated.compareAndSet(false, true)) {
                            return;
                        }
                        LlmClientException mapped;
                        if (response != null && !response.isSuccessful()) {
                            mapped = mapHttpError(response.code());
                        } else if (HttpClientConfig.isTimeoutException(t)) {
                            // 注意：okhttp-sse 在 onOpen 后若发生块间 readTimeout，仍会携带 200 Response 对象，
                            // 因此必须在判断 response.isSuccessful() 前优先识别超时异常
                            mapped =
                                    new LlmClientException(
                                            "llm_timeout", 0, "LLM stream timed out", t);
                        } else if (response != null && response.isSuccessful() && !opened.get()) {
                            mapped =
                                    new LlmClientException(
                                            "llm_protocol_error",
                                            response.code(),
                                            "Invalid SSE response",
                                            t);
                        } else if (t instanceof ProtocolException) {
                            mapped =
                                    new LlmClientException(
                                            "llm_protocol_error", 0, "LLM protocol error", t);
                        } else {
                            mapped =
                                    new LlmClientException(
                                            "llm_provider_error",
                                            0,
                                            "LLM stream transport error",
                                            t);
                        }
                        completion.completeExceptionally(mapped);
                    }
                };

        EventSource eventSource =
                EventSources.createFactory(callClient).newEventSource(httpRequest, sseListener);

        long pollMs =
                cancelPollInterval != null
                        ? Math.max(10L, cancelPollInterval.toMillis())
                        : DEFAULT_CANCEL_POLL_INTERVAL.toMillis();
        // 总超时截止时间：okhttp-sse 在 onOpen 前会调用 call.timeoutEarlyExit() 退出 OkHttp callTimeout 计时，
        // 故由调用方虚拟线程严格按 totalTimeoutSec 控制已建连 SSE 流的总耗时上限
        long deadlineNanos = System.nanoTime() + Duration.ofSeconds(totalTimeoutSec).toNanos();

        while (true) {
            if (cancellationCheck != null && cancellationCheck.getAsBoolean()) {
                terminateAndCancel(stateLock, terminated, eventSource);
                throw new LlmClientException("llm_cancelled", "LLM stream cancelled");
            }
            long remainingDeadlineMs =
                    TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingDeadlineMs <= 0) {
                terminateAndCancel(stateLock, terminated, eventSource);
                throw new LlmClientException("llm_timeout", "LLM stream timed out");
            }
            long waitMs = Math.min(pollMs, remainingDeadlineMs);
            try {
                StreamResult result = completion.get(waitMs, TimeUnit.MILLISECONDS);
                if (listener != null) {
                    listener.onCompleted(result);
                }
                return result;
            } catch (TimeoutException ignored) {
                // 等待超时后回到循环顶部统一校验取消信号与总超时截止时间
            } catch (InterruptedException e) {
                terminateAndCancel(stateLock, terminated, eventSource);
                Thread.currentThread().interrupt();
                throw new LlmClientException("llm_interrupted", 0, "LLM stream interrupted", e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof LlmClientException lce) {
                    throw lce;
                }
                throw new LlmClientException(
                        "llm_provider_error",
                        0,
                        cause != null && cause.getMessage() != null
                                ? cause.getMessage()
                                : "LLM stream failed",
                        cause);
            }
        }
    }

    private static void terminateAndCancel(
            Object stateLock, AtomicBoolean terminated, EventSource eventSource) {
        // 在状态锁内将 terminated 置 true，确保返回前不会再有在途 onEvent 触发增量回调
        synchronized (stateLock) {
            terminated.set(true);
        }
        eventSource.cancel();
    }

    private static LlmClientException wrapStreamEventException(Exception e) {
        if (e instanceof LlmClientException lce) {
            return lce;
        }
        if (e instanceof JsonProcessingException) {
            return new LlmClientException("llm_protocol_error", 0, "Invalid SSE chunk JSON", e);
        }
        return new LlmClientException(
                "llm_protocol_error", 0, "Stream event processing error", e);
    }

    private static StreamResult buildStreamResult(
            StringBuilder contentBuf,
            StringBuilder reasoningBuf,
            TreeMap<Integer, ToolCallAccumulator> toolAccumulators,
            String finishReason,
            UsageInfo usage) {
        List<MergedToolCall> mergedCalls = new ArrayList<>(toolAccumulators.size());
        for (Map.Entry<Integer, ToolCallAccumulator> entry : toolAccumulators.entrySet()) {
            ToolCallAccumulator acc = entry.getValue();
            String callId =
                    (acc.callId == null || acc.callId.isBlank())
                            ? "call_" + entry.getKey()
                            : acc.callId;
            mergedCalls.add(new MergedToolCall(callId, acc.name, acc.arguments.toString()));
        }
        return new StreamResult(
                contentBuf.toString(),
                reasoningBuf.toString(),
                mergedCalls,
                finishReason,
                usage);
    }

    private String processStreamChoices(
            JsonNode chunkNode,
            StringBuilder contentBuf,
            StringBuilder reasoningBuf,
            TreeMap<Integer, ToolCallAccumulator> toolAccumulators,
            StreamListener listener) {
        String finishReason = null;
        JsonNode choices = chunkNode.get("choices");
        if (choices != null && choices.isArray() && !choices.isEmpty()) {
            JsonNode choice = choices.get(0);
            String fr = textOrNull(choice.get("finish_reason"));
            if (fr != null) {
                finishReason = fr;
            }
            JsonNode delta = choice.get("delta");
            if (delta != null && delta.isObject()) {
                String contentDelta = textOrNull(delta.get("content"));
                if (contentDelta != null && !contentDelta.isEmpty()) {
                    contentBuf.append(contentDelta);
                    if (listener != null) {
                        listener.onContentDelta(contentDelta);
                    }
                }

                String reasoningDelta = extractReasoningDelta(delta);
                if (reasoningDelta != null && !reasoningDelta.isEmpty()) {
                    reasoningBuf.append(reasoningDelta);
                    if (listener != null) {
                        listener.onReasoningDelta(reasoningDelta);
                    }
                }

                JsonNode toolCallsNode = delta.get("tool_calls");
                if (toolCallsNode != null && toolCallsNode.isArray()) {
                    for (JsonNode tcDelta : toolCallsNode) {
                        int index = tcDelta.path("index").asInt(0);
                        if (index < 0 || index >= MAX_TOOL_CALLS) {
                            throw new LlmClientException(
                                    "llm_protocol_error", "Tool call index out of range");
                        }
                        ToolCallAccumulator acc =
                                toolAccumulators.computeIfAbsent(
                                        index, k -> new ToolCallAccumulator());
                        String idPart = textOrNull(tcDelta.get("id"));
                        if (idPart != null && !idPart.isEmpty()) {
                            acc.callId = idPart;
                        }
                        JsonNode fn = tcDelta.get("function");
                        String namePart = null;
                        String argsPart = null;
                        if (fn != null && fn.isObject()) {
                            namePart = textOrNull(fn.get("name"));
                            if (namePart != null && !namePart.isEmpty()) {
                                acc.name += namePart;
                            }
                            argsPart = textOrNull(fn.get("arguments"));
                            if (argsPart != null && !argsPart.isEmpty()) {
                                acc.argBytes +=
                                        argsPart.getBytes(StandardCharsets.UTF_8).length;
                                if (acc.argBytes > MAX_TOOL_ARGUMENT_BYTES) {
                                    throw new LlmClientException(
                                            "llm_protocol_error", "Tool arguments exceed limit");
                                }
                                acc.arguments.append(argsPart);
                            }
                        }
                        if (listener != null) {
                            listener.onToolCallDelta(index, acc.callId, namePart, argsPart);
                        }
                    }
                }
            }
        }
        return finishReason;
    }

    private Map<String, Object> buildRequestBody(
            RuntimeModelProfile runtime, ChatCompletionRequest request, boolean stream) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", runtime.model());
        body.put("stream", stream);
        if (stream) {
            body.put("stream_options", Map.of("include_usage", true));
        }

        List<Map<String, Object>> serializedMessages =
                new ArrayList<>(request.messages().size());
        for (ChatMessage msg : request.messages()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("role", msg.role());
            m.put("content", msg.content() != null ? msg.content() : "");
            if (msg.toolCallId() != null) {
                m.put("tool_call_id", msg.toolCallId());
            }
            if (msg.toolCalls() != null && !msg.toolCalls().isEmpty()) {
                m.put("tool_calls", msg.toolCalls());
            }
            serializedMessages.add(m);
        }
        body.put("messages", serializedMessages);

        int maxTokens =
                request.maxTokens() != null
                        ? Math.min(request.maxTokens(), runtime.maxOutputTokens())
                        : runtime.maxOutputTokens();
        body.put("max_tokens", maxTokens);

        Double temp = request.temperature() != null ? request.temperature() : runtime.temperature();
        if (temp != null) {
            body.put("temperature", temp);
        }

        if (request.tools() != null && !request.tools().isEmpty() && runtime.supportsTools()) {
            body.put("tools", request.tools());
            if (request.toolChoice() != null) {
                body.put("tool_choice", request.toolChoice());
            }
            if (runtime.supportsParallelToolCalls()) {
                body.put("parallel_tool_calls", true);
            }
        }
        return body;
    }

    private Request buildPostRequest(
            RuntimeModelProfile runtime,
            ChatCompletionRequest request,
            boolean stream,
            String acceptHeader) {
        String bodyJson = serializeBody(buildRequestBody(runtime, request, stream));
        return new Request.Builder()
                .url(buildEndpointUrl(runtime.baseUrl()))
                .header("Authorization", "Bearer " + runtime.apiKey())
                .header("Content-Type", "application/json")
                .header("Accept", acceptHeader)
                .post(
                        RequestBody.create(
                                bodyJson.getBytes(StandardCharsets.UTF_8),
                                HttpClientConfig.JSON_MEDIA_TYPE))
                .build();
    }

    private String serializeBody(Map<String, Object> bodyMap) {
        try {
            return objectMapper.writeValueAsString(bodyMap);
        } catch (JsonProcessingException e) {
            throw new LlmClientException(
                    "llm_request_invalid", 0, "Failed to serialize request", e);
        }
    }

    private static String buildEndpointUrl(String baseUrl) {
        String normalized =
                baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return normalized + "/chat/completions";
    }

    private static int resolveCompleteTimeoutSeconds(
            RuntimeModelProfile runtime, ChatCompletionRequest request) {
        int cap = Math.max(1, runtime.requestTimeoutSeconds());
        if (request.timeoutSeconds() == null || request.timeoutSeconds() <= 0) {
            return cap;
        }
        return Math.max(1, Math.min(request.timeoutSeconds(), cap));
    }

    private static LlmClientException mapHttpError(int status) {
        if (status == 401 || status == 403) {
            return new LlmClientException("llm_auth_failed", status, "Provider auth failed", null);
        }
        if (status == 429) {
            return new LlmClientException(
                    "llm_rate_limited", status, "Provider rate limited", null);
        }
        if (status == 408 || status == 504) {
            return new LlmClientException("llm_timeout", status, "Provider timeout", null);
        }
        return new LlmClientException(
                "llm_provider_error", status, "Provider HTTP " + status, null);
    }

    private static UsageInfo parseUsage(JsonNode usageNode) {
        if (usageNode == null || usageNode.isNull() || !usageNode.isObject()) {
            return new UsageInfo(null, null, null);
        }
        Integer input =
                usageNode.hasNonNull("prompt_tokens")
                        ? usageNode.get("prompt_tokens").asInt()
                        : null;
        Integer output =
                usageNode.hasNonNull("completion_tokens")
                        ? usageNode.get("completion_tokens").asInt()
                        : null;
        Integer total =
                usageNode.hasNonNull("total_tokens") ? usageNode.get("total_tokens").asInt() : null;
        return new UsageInfo(input, output, total);
    }

    private static String extractMessageContent(JsonNode messageNode) {
        if (messageNode == null || messageNode.isMissingNode()) {
            return "";
        }
        JsonNode contentNode = messageNode.get("content");
        if (contentNode == null || contentNode.isNull()) {
            return "";
        }
        if (contentNode.isTextual()) {
            return contentNode.asText();
        }
        return "";
    }

    private static String extractReasoningDelta(JsonNode delta) {
        String rc = textOrNull(delta.get("reasoning_content"));
        if (rc != null) {
            return rc;
        }
        return textOrNull(delta.get("reasoning"));
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isNull() || !node.isTextual()) {
            return null;
        }
        return node.asText();
    }

    private static final class ToolCallAccumulator {
        String callId = "";
        String name = "";
        final StringBuilder arguments = new StringBuilder();
        int argBytes = 0;
    }
}
