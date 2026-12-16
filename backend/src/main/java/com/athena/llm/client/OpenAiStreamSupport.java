package com.athena.llm.client;

import com.athena.config.HttpClientConfig;
import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.LlmClientException;
import com.athena.llm.client.OpenAiStreamingClient.MergedToolCall;
import com.athena.llm.client.OpenAiStreamingClient.StreamListener;
import com.athena.llm.client.OpenAiStreamingClient.StreamResult;
import com.athena.llm.client.OpenAiStreamingClient.UsageInfo;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.openai.core.JsonString;
import com.openai.core.JsonValue;
import com.openai.errors.OpenAIServiceException;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * OpenAI 兼容请求构建、流式分片累积与异常映射辅助器。
 */
final class OpenAiStreamSupport {

    private OpenAiStreamSupport() {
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
        OpenAiStreamingClient.ResponseFormatJsonSchema rf = req.responseFormat();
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
                (int) usage.totalTokens());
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
            if (++chunkCount > OpenAiStreamingClient.MAX_STREAM_CHUNKS) {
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
            if (idx < 0 || idx >= OpenAiStreamingClient.MAX_TOOL_CALLS) {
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
                if (acc.argBytes > OpenAiStreamingClient.MAX_TOOL_ARGUMENT_BYTES) {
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
            if (sb.length() + delta.length() > OpenAiStreamingClient.MAX_ACCUMULATED_TEXT_CHARS) {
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
