package com.athena.conversation.nodes;

import com.athena.config.JacksonConfig;
import com.athena.conversation.context.CanonicalHistoryChannel;
import com.athena.conversation.context.CanonicalHistoryEntry;
import com.athena.conversation.context.ContextCompactionNode;
import com.athena.conversation.context.ContextProjector;
import com.athena.conversation.context.WorkingContextView;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.graph.runtime.StreamMode;
import com.athena.llm.client.LlmJsonSchemaFormat;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRequest;
import com.athena.llm.client.LlmRole;
import com.athena.llm.client.LlmStreamListener;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.fasterxml.jackson.core.JsonProcessingException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class LlmNodeExecutor {

    private static final Logger log = LoggerFactory.getLogger(LlmNodeExecutor.class);
    private static final String KEY_USER_TEXT = "user_text";
    private static final ContextProjector CONTEXT_PROJECTOR = new ContextProjector();

    private LlmNodeExecutor() {}

    @SuppressWarnings("unchecked")
    public static NodeAction create(NodeSpec spec) {
        Map<String, Object> cfg = spec.config() == null ? Map.of() : spec.config();
        String modelProfileId = str(cfg.get("model_profile_id"));
        String promptVersionId = str(cfg.get("prompt_version_id"));
        String systemPromptInline = str(cfg.get("system_prompt_inline"));
        String inputChannel = str(cfg.get("input_channel"));
        String outputChannel = str(cfg.get("output_channel"));
        String reasoningEffort = str(cfg.get("reasoning_effort"));
        boolean streamEnabled = !Boolean.FALSE.equals(cfg.get("stream_enabled"));
        Map<String, Object> outputSchema =
                cfg.get("output_schema") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        return (state, ctx) ->
                execute(
                        spec.id(),
                        modelProfileId,
                        promptVersionId,
                        systemPromptInline,
                        inputChannel,
                        outputChannel,
                        reasoningEffort,
                        streamEnabled,
                        outputSchema,
                        state,
                        ctx);
    }

    private static NodeOutcome execute(
            String nodeId,
            String modelProfileId,
            String promptVersionId,
            String systemPromptInline,
            String inputChannel,
            String outputChannel,
            String reasoningEffort,
            boolean streamEnabled,
            Map<String, Object> outputSchema,
            NodeStateView state,
            NodeContext ctx) {
        LlmNodeRuntime runtime = ctx.extension(LlmNodeRuntime.class).orElse(null);
        if (runtime == null
                || runtime.llmClient() == null
                || runtime.modelProfileService() == null) {
            return new StateUpdate(Map.of());
        }
        String effectiveProfileId =
                !modelProfileId.isEmpty() ? modelProfileId : runtime.defaultModelProfileId();
        String effectiveReasoningEffort =
                !reasoningEffort.isEmpty()
                        ? reasoningEffort
                        : str(state.inputPayload().get("reasoning_effort"));
        validateLlmPolicy(ctx, effectiveProfileId, effectiveReasoningEffort);

        RuntimeModelProfile profile =
                runtime.modelProfileService().resolveRuntimeCredentials(effectiveProfileId);
        String overridePromptVersionId =
                str(state.inputPayload().get("override_prompt_version_id"));
        String effectivePromptVersionId =
                !overridePromptVersionId.isEmpty() ? overridePromptVersionId : promptVersionId;
        String systemPrompt =
                resolveSystemPrompt(runtime, effectivePromptVersionId, systemPromptInline);
        List<LlmMessage> messages = buildMessages(systemPrompt, inputChannel, state);
        List<LlmToolDefinition> tools = resolveTools(runtime, ctx);

        LlmRequest request =
                buildLlmRequest(
                        nodeId, runtime, messages, tools, effectiveReasoningEffort, outputSchema);

        long startedAt = System.nanoTime();
        long[] ttftMs = new long[] {-1L};
        LlmStreamListener listener =
                buildStreamListener(ctx, nodeId, streamEnabled, startedAt, ttftMs);
        LlmStreamResult result = runtime.llmClient().stream(profile, request, listener);
        reportTelemetry(ctx, result, ttftMs[0] >= 0L ? ttftMs[0] : null);
        return buildOutcome(outputChannel, result);
    }

    private static void validateLlmPolicy(
            NodeContext ctx, String profileId, String reasoningEffort) {
        if (!ctx.effectivePolicy().modelPolicy().allowsModel(profileId)) {
            throw new GraphExecutionException(
                    "model_not_allowed", "CapabilityPolicy forbids model profile: " + profileId);
        }
        if (!reasoningEffort.isEmpty()
                && !ctx.effectivePolicy().modelPolicy().allowsReasoningEffort(reasoningEffort)) {
            throw new GraphExecutionException(
                    "reasoning_effort_not_allowed",
                    "CapabilityPolicy forbids reasoning effort: " + reasoningEffort);
        }
    }

    private static LlmRequest buildLlmRequest(
            String nodeId,
            LlmNodeRuntime runtime,
            List<LlmMessage> messages,
            List<LlmToolDefinition> tools,
            String reasoningEffort,
            Map<String, Object> outputSchema) {
        LlmRequest.Builder reqBuilder =
                LlmRequest.builder().messages(messages).tools(tools).sessionId(runtime.sessionId());
        if (!reasoningEffort.isEmpty()) {
            try {
                reqBuilder.reasoningEffort(
                        com.athena.llm.enums.ReasoningEffort.valueOf(
                                reasoningEffort.toUpperCase()));
            } catch (IllegalArgumentException ignored) {
                // 忽略无法映射的 reasoning_effort 枚举值。
            }
        }
        if (outputSchema != null && !outputSchema.isEmpty()) {
            reqBuilder.responseFormat(
                    new LlmJsonSchemaFormat(nodeId + "_output", outputSchema, false));
        }
        return reqBuilder.build();
    }

    private static NodeOutcome buildOutcome(String outputChannel, LlmStreamResult result) {
        Map<String, Object> writes = new LinkedHashMap<>();
        if (!outputChannel.isEmpty()) {
            writes.put(outputChannel, result.content() == null ? "" : result.content());
        }
        if (result.toolCalls() != null && !result.toolCalls().isEmpty()) {
            List<Map<String, Object>> calls = new ArrayList<>();
            for (var tc : result.toolCalls()) {
                calls.add(
                        Map.of(
                                "call_id", tc.id(),
                                "tool_id", tc.name(),
                                "arguments_json",
                                        tc.argumentsJson().isEmpty() ? "{}" : tc.argumentsJson()));
            }
            writes.put("pending_tool_calls", calls);
        }
        return new StateUpdate(writes);
    }

    private static void reportTelemetry(NodeContext ctx, LlmStreamResult result, Long ttftMs) {
        if (ctx.telemetryCollector() == null || result == null) {
            return;
        }
        var usage = result.usage();
        int inputTokens = usage != null ? usage.inputTokens() : 0;
        int cachedTokens = usage != null ? usage.cachedInputTokens() : 0;
        int outputTokens = usage != null ? usage.outputTokens() : 0;
        ctx.telemetryCollector()
                .recordLlmUsage(ctx.taskId(), ttftMs, inputTokens, cachedTokens, outputTokens);
    }

    private static String resolveSystemPrompt(
            LlmNodeRuntime runtime, String promptVersionId, String inlineFallback) {
        if (!promptVersionId.isEmpty() && runtime.bindings() != null) {
            return runtime.bindings()
                    .resolvePromptContent(promptVersionId)
                    .filter(content -> !content.isBlank())
                    .orElse(inlineFallback);
        }
        return inlineFallback;
    }

    private static List<LlmToolDefinition> resolveTools(LlmNodeRuntime runtime, NodeContext ctx) {
        if (runtime.bindings() == null) {
            return List.of();
        }
        if (ctx.effectivePolicy().toolPolicy().allowedTools() != null
                && ctx.effectivePolicy().toolPolicy().allowedTools().isEmpty()) {
            return List.of();
        }
        return runtime.bindings().resolveToolDefinitions(ctx);
    }

    private static List<LlmMessage> buildMessages(
            String systemPrompt, String inputChannel, NodeStateView state) {
        List<CanonicalHistoryEntry> history = extractHistory(state);
        if (!history.isEmpty()) {
            WorkingContextView working = extractWorkingContext(state);
            return CONTEXT_PROJECTOR.project(systemPrompt, "", working, history);
        }
        List<LlmMessage> messages = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            messages.add(LlmMessage.ofText(LlmRole.SYSTEM, systemPrompt));
        }
        messages.add(LlmMessage.ofText(LlmRole.USER, resolveUserInput(inputChannel, state)));
        return messages;
    }

    private static String resolveUserInput(String inputChannel, NodeStateView state) {
        Map<String, Object> inputPayload = state.inputPayload();
        if (!inputChannel.isEmpty()) {
            Object channelVal = state.get(inputChannel);
            if (isNonEmptyValue(channelVal)) {
                return formatInputValue(channelVal);
            }
            return formatInputPayload(inputPayload);
        }
        String payloadText = formatInputPayload(inputPayload);
        Map<String, Object> nonEmptySnapshot = filterNonEmptyEntries(state.snapshot());
        if (!payloadText.isEmpty() && nonEmptySnapshot.isEmpty()) {
            return payloadText;
        }
        if (payloadText.isEmpty()) {
            return nonEmptySnapshot.isEmpty() ? "" : formatInputValue(nonEmptySnapshot);
        }
        return payloadText + "\n" + formatInputValue(nonEmptySnapshot);
    }

    private static String formatInputPayload(@Nullable Map<String, Object> payload) {
        if (payload == null || payload.isEmpty()) {
            return "";
        }
        if (payload.get(KEY_USER_TEXT) instanceof String userText && !userText.isBlank()) {
            return userText;
        }
        return formatInputValue(payload);
    }

    private static Map<String, Object> filterNonEmptyEntries(
            @Nullable Map<String, Object> snapshot) {
        if (snapshot == null || snapshot.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> filtered = new LinkedHashMap<>();
        snapshot.forEach((key, value) -> {
            if (isNonEmptyValue(value)) {
                filtered.put(key, value);
            }
        });
        return filtered;
    }

    private static boolean isNonEmptyValue(@Nullable Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof String s) {
            return !s.isBlank();
        }
        if (value instanceof Collection<?> c) {
            return !c.isEmpty();
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        return true;
    }

    private static String formatInputValue(@Nullable Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof String s) {
            return s;
        }
        try {
            return JacksonConfig.sharedJsonMapper().writeValueAsString(value);
        } catch (JsonProcessingException e) {
            log.warn(
                    "format_input_value_json_failed valueType={} err={}",
                    value.getClass().getSimpleName(),
                    e.getMessage());
            return String.valueOf(value);
        }
    }

    private static List<CanonicalHistoryEntry> extractHistory(NodeStateView state) {
        Object raw = state.get(CanonicalHistoryChannel.DEFAULT_NAME);
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<CanonicalHistoryEntry> result = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof CanonicalHistoryEntry entry) {
                result.add(entry);
            } else if (item instanceof Map<?, ?>) {
                result.add(
                        JacksonConfig.sharedJsonMapper()
                                .convertValue(item, CanonicalHistoryEntry.class));
            }
        }
        return result;
    }

    private static WorkingContextView extractWorkingContext(NodeStateView state) {
        Object raw = state.get(ContextCompactionNode.WORKING_CONTEXT_CHANNEL);
        if (raw instanceof WorkingContextView view) {
            return view;
        }
        if (raw instanceof Map<?, ?>) {
            return JacksonConfig.sharedJsonMapper().convertValue(raw, WorkingContextView.class);
        }
        return WorkingContextView.empty();
    }

    private static LlmStreamListener buildStreamListener(
            NodeContext ctx, String nodeId, boolean streamEnabled, long startedAt, long[] ttftMs) {
        return new LlmStreamListener() {
            @Override
            public void onContentDelta(String delta) {
                if (ttftMs[0] < 0L) {
                    ttftMs[0] = Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L);
                }
                if (streamEnabled && delta != null && !delta.isEmpty()) {
                    ctx.streamSink()
                            .emit(
                                    StreamMode.MESSAGES,
                                    "text_delta",
                                    ctx.checkpointNs(),
                                    ctx.superstep(),
                                    nodeId,
                                    Map.of("text", delta));
                }
            }

            @Override
            public void onReasoningDelta(String delta) {
                if (ttftMs[0] < 0L) {
                    ttftMs[0] = Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L);
                }
                if (streamEnabled && delta != null && !delta.isEmpty()) {
                    ctx.streamSink()
                            .emit(
                                    StreamMode.MESSAGES,
                                    "reasoning_delta",
                                    ctx.checkpointNs(),
                                    ctx.superstep(),
                                    nodeId,
                                    Map.of("text", delta));
                }
            }
        };
    }

    private static String str(Object value) {
        return value instanceof String s ? s.trim() : "";
    }
}
