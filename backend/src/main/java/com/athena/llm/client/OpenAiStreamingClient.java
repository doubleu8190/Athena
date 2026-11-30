package com.athena.llm.client;

import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 基于 JDK HttpClient 的 OpenAI 兼容 Chat Completions 流式与非流式客户端。
 */
@Component
public class OpenAiStreamingClient {

    public static final int MAX_STREAM_CHUNKS = 65_536;
    public static final int MAX_TOOL_CALLS = 8;
    public static final int MAX_TOOL_ARGUMENT_BYTES = 64 * 1024;

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    @Autowired
    public OpenAiStreamingClient() {
        this(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build(),
                createDefaultMapper());
    }

    public OpenAiStreamingClient(HttpClient httpClient, ObjectMapper objectMapper) {
        this.httpClient = httpClient;
        this.objectMapper = objectMapper;
    }

    private static ObjectMapper createDefaultMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        return mapper;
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
            Integer timeoutSeconds) {}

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

        default void onToolCallDelta(int index, String callId, String nameDelta, String argumentsDelta) {}

        default void onCompleted(StreamResult result) {}
    }

    public static class LlmClientException extends RuntimeException {
        private final String errorCode;
        private final int statusCode;

        public LlmClientException(String errorCode, String message) {
            this(errorCode, 0, message, null);
        }

        public LlmClientException(String errorCode, int statusCode, String message, Throwable cause) {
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
        int timeoutSeconds = resolveTimeoutSeconds(runtime, request);
        Map<String, Object> bodyMap = buildRequestBody(runtime, request, false);
        String bodyJson = serializeBody(bodyMap);

        HttpRequest httpRequest =
                HttpRequest.newBuilder()
                        .uri(buildEndpointUri(runtime.baseUrl()))
                        .timeout(Duration.ofSeconds(timeoutSeconds))
                        .header("Authorization", "Bearer " + runtime.apiKey())
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                        .build();

        HttpResponse<String> response;
        try {
            response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (java.net.http.HttpTimeoutException e) {
            throw new LlmClientException("llm_timeout", 0, "LLM request timed out", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmClientException("llm_interrupted", 0, "LLM request interrupted", e);
        } catch (IOException e) {
            throw new LlmClientException("llm_provider_error", 0, "LLM transport error", e);
        }

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw mapHttpError(response.statusCode());
        }

        try {
            JsonNode root = objectMapper.readTree(response.body());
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
     * 发起流式 Chat Completions 请求，逐行解析 SSE data 块并合并增量。
     */
    public StreamResult stream(
            RuntimeModelProfile runtime, ChatCompletionRequest request, StreamListener listener) {
        if (!runtime.supportsStream()) {
            throw new LlmClientException("llm_capability_error", "Model profile does not support streaming");
        }
        int timeoutSeconds = resolveTimeoutSeconds(runtime, request);
        Map<String, Object> bodyMap = buildRequestBody(runtime, request, true);
        String bodyJson = serializeBody(bodyMap);

        HttpRequest httpRequest =
                HttpRequest.newBuilder()
                        .uri(buildEndpointUri(runtime.baseUrl()))
                        .timeout(Duration.ofSeconds(timeoutSeconds))
                        .header("Authorization", "Bearer " + runtime.apiKey())
                        .header("Content-Type", "application/json")
                        .header("Accept", "text/event-stream")
                        .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                        .build();

        HttpResponse<InputStream> response;
        try {
            response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
        } catch (java.net.http.HttpTimeoutException e) {
            throw new LlmClientException("llm_timeout", 0, "LLM stream request timed out", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmClientException("llm_interrupted", 0, "LLM stream interrupted", e);
        } catch (IOException e) {
            throw new LlmClientException("llm_provider_error", 0, "LLM stream transport error", e);
        }

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            try (InputStream err = response.body()) {
                if (err != null) {
                    err.readAllBytes();
                }
            } catch (IOException ignored) {
                // 忽略错误体读取异常，统一按 HTTP 状态码映射
            }
            throw mapHttpError(response.statusCode());
        }

        StringBuilder contentBuf = new StringBuilder();
        StringBuilder reasoningBuf = new StringBuilder();
        TreeMap<Integer, ToolCallAccumulator> toolAccumulators = new TreeMap<>();
        String finishReason = null;
        UsageInfo usage = new UsageInfo(null, null, null);
        int chunks = 0;

        StringBuilder dataBuf = new StringBuilder();
        try (BufferedReader reader =
                new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new LlmClientException("llm_interrupted", "Stream interrupted");
                }
                if (line.isBlank()) {
                    if (!dataBuf.isEmpty()) {
                        String eventData = dataBuf.toString().trim();
                        dataBuf.setLength(0);
                        if ("[DONE]".equals(eventData)) {
                            break;
                        }
                        chunks++;
                        if (chunks > MAX_STREAM_CHUNKS) {
                            throw new LlmClientException("llm_protocol_error", "Too many stream chunks");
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
                    }
                    continue;
                }
                if (line.startsWith(":")) {
                    continue;
                }
                if (line.startsWith("data:")) {
                    String part = line.substring("data:".length());
                    if (part.startsWith(" ")) {
                        part = part.substring(1);
                    }
                    if (!dataBuf.isEmpty()) {
                        dataBuf.append('\n');
                    }
                    dataBuf.append(part);
                }
            }
            // 流末尾若无尾部空行且仍有缓冲数据，补充解析最后一条事件
            if (!dataBuf.isEmpty()) {
                String eventData = dataBuf.toString().trim();
                if (!eventData.isEmpty() && !"[DONE]".equals(eventData)) {
                    chunks++;
                    if (chunks > MAX_STREAM_CHUNKS) {
                        throw new LlmClientException("llm_protocol_error", "Too many stream chunks");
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
                }
            }
        } catch (LlmClientException e) {
            throw e;
        } catch (IOException e) {
            throw new LlmClientException("llm_provider_error", 0, "Stream read error", e);
        }

        List<MergedToolCall> mergedCalls = new ArrayList<>(toolAccumulators.size());
        for (Map.Entry<Integer, ToolCallAccumulator> entry : toolAccumulators.entrySet()) {
            ToolCallAccumulator acc = entry.getValue();
            String callId =
                    (acc.callId == null || acc.callId.isBlank())
                            ? "call_" + entry.getKey()
                            : acc.callId;
            mergedCalls.add(new MergedToolCall(callId, acc.name, acc.arguments.toString()));
        }

        StreamResult result =
                new StreamResult(
                        contentBuf.toString(),
                        reasoningBuf.toString(),
                        mergedCalls,
                        finishReason,
                        usage);
        if (listener != null) {
            listener.onCompleted(result);
        }
        return result;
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
                                            "llm_protocol_error",
                                            "Tool arguments exceed limit");
                                }
                                acc.arguments.append(argsPart);
                            }
                        }
                        if (listener != null) {
                            listener.onToolCallDelta(
                                    index,
                                    acc.callId,
                                    namePart,
                                    argsPart);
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

        List<Map<String, Object>> serializedMessages = new ArrayList<>(request.messages().size());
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

    private String serializeBody(Map<String, Object> bodyMap) {
        try {
            return objectMapper.writeValueAsString(bodyMap);
        } catch (JsonProcessingException e) {
            throw new LlmClientException("llm_request_invalid", 0, "Failed to serialize request", e);
        }
    }

    private static URI buildEndpointUri(String baseUrl) {
        String normalized = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return URI.create(normalized + "/chat/completions");
    }

    private static int resolveTimeoutSeconds(RuntimeModelProfile runtime, ChatCompletionRequest request) {
        int cap = runtime.requestTimeoutSeconds();
        if (request.timeoutSeconds() == null || request.timeoutSeconds() <= 0) {
            return cap;
        }
        return Math.min(request.timeoutSeconds(), cap);
    }

    private static LlmClientException mapHttpError(int status) {
        if (status == 401 || status == 403) {
            return new LlmClientException("llm_auth_failed", status, "Provider auth failed", null);
        }
        if (status == 429) {
            return new LlmClientException("llm_rate_limited", status, "Provider rate limited", null);
        }
        if (status == 408 || status == 504) {
            return new LlmClientException("llm_timeout", status, "Provider timeout", null);
        }
        return new LlmClientException("llm_provider_error", status, "Provider HTTP " + status, null);
    }

    private static UsageInfo parseUsage(JsonNode usageNode) {
        if (usageNode == null || usageNode.isNull() || !usageNode.isObject()) {
            return new UsageInfo(null, null, null);
        }
        Integer input = usageNode.hasNonNull("prompt_tokens") ? usageNode.get("prompt_tokens").asInt() : null;
        Integer output =
                usageNode.hasNonNull("completion_tokens") ? usageNode.get("completion_tokens").asInt() : null;
        Integer total = usageNode.hasNonNull("total_tokens") ? usageNode.get("total_tokens").asInt() : null;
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
