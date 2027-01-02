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
import com.athena.graph.declarative.LlmNodeContract;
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
        Map<String, Object> outputSchema =
                cfg.get(LlmNodeContract.CFG_OUTPUT_SCHEMA) instanceof Map<?, ?> m
                        ? (Map<String, Object>) m
                        : null;
        boolean parseJsonOutput = shouldParseJsonOutput(cfg, outputSchema);
        LlmNodeConfig config =
                new LlmNodeConfig(
                        spec.id(),
                        str(cfg.get(LlmNodeContract.CFG_MODEL_PROFILE_ID)),
                        str(cfg.get(LlmNodeContract.CFG_PROMPT_VERSION_ID)),
                        str(cfg.get(LlmNodeContract.CFG_SYSTEM_PROMPT_INLINE)),
                        str(cfg.get(LlmNodeContract.CFG_INPUT_CHANNEL)),
                        extractStringList(cfg.get(LlmNodeContract.CFG_INPUT_CHANNELS)),
                        str(cfg.get(LlmNodeContract.CFG_OUTPUT_CHANNEL)),
                        str(cfg.get(LlmNodeContract.CFG_REASONING_EFFORT)),
                        !Boolean.FALSE.equals(cfg.get(LlmNodeContract.CFG_STREAM_ENABLED)),
                        outputSchema,
                        parseJsonOutput,
                        extractPositiveInt(cfg.get(LlmNodeContract.CFG_MAX_INPUT_CHARS)));
        return (state, ctx) -> execute(config, state, ctx);
    }

    private static boolean shouldParseJsonOutput(
            Map<String, Object> config, @Nullable Map<String, Object> outputSchema) {
        Object explicitFlag = config.get(LlmNodeContract.CFG_PARSE_JSON_OUTPUT);
        if (explicitFlag != null) {
            return Boolean.TRUE.equals(explicitFlag);
        }
        return outputSchema != null && !outputSchema.isEmpty();
    }

    private static NodeOutcome execute(
            LlmNodeConfig config, NodeStateView state, NodeContext ctx) {
        LlmNodeRuntime runtime = ctx.extension(LlmNodeRuntime.class).orElse(null);
        if (runtime == null
                || runtime.llmClient() == null
                || runtime.modelProfileService() == null) {
            return new StateUpdate(Map.of());
        }
        String effectiveProfileId =
                !config.modelProfileId().isEmpty()
                        ? config.modelProfileId()
                        : runtime.defaultModelProfileId();
        String effectiveReasoningEffort =
                !config.reasoningEffort().isEmpty()
                        ? config.reasoningEffort()
                        : str(state.inputPayload().get(LlmNodeContract.CFG_REASONING_EFFORT));
        validateLlmPolicy(ctx, effectiveProfileId, effectiveReasoningEffort);

        RuntimeModelProfile profile =
                runtime.modelProfileService().resolveRuntimeCredentials(effectiveProfileId);
        String overridePromptVersionId =
                str(state.inputPayload().get(LlmNodeContract.INPUT_OVERRIDE_PROMPT_VERSION_ID));
        String effectivePromptVersionId =
                !overridePromptVersionId.isEmpty()
                        ? overridePromptVersionId
                        : config.promptVersionId();
        String systemPrompt =
                resolveSystemPrompt(
                        runtime, effectivePromptVersionId, config.systemPromptInline());
        List<LlmMessage> messages =
                buildMessages(
                        systemPrompt,
                        config.inputChannel(),
                        config.inputChannels(),
                        state,
                        config.maxInputChars());
        List<LlmToolDefinition> tools = resolveTools(runtime, ctx);

        LlmRequest request =
                buildLlmRequest(
                        config, runtime, messages, tools, effectiveReasoningEffort);

        long startedAt = System.nanoTime();
        long[] ttftMs = new long[] {-1L};
        LlmStreamListener listener =
                buildStreamListener(ctx, config.nodeId(), config.streamEnabled(), startedAt, ttftMs);
        LlmStreamResult result = runtime.llmClient().stream(profile, request, listener);
        reportTelemetry(ctx, result, ttftMs[0] >= 0L ? ttftMs[0] : null);
        return buildOutcome(config, ctx.runId(), result);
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
            LlmNodeConfig config,
            LlmNodeRuntime runtime,
            List<LlmMessage> messages,
            List<LlmToolDefinition> tools,
            String reasoningEffort) {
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
        Map<String, Object> outputSchema = config.outputSchema();
        if (outputSchema != null && !outputSchema.isEmpty()) {
            reqBuilder.responseFormat(
                    new LlmJsonSchemaFormat(config.nodeId() + "_output", outputSchema, false));
        }
        return reqBuilder.build();
    }

    private static NodeOutcome buildOutcome(
            LlmNodeConfig config, @Nullable String runId, LlmStreamResult result) {
        Map<String, Object> writes = new LinkedHashMap<>();
        String outputChannel = config.outputChannel();
        if (!outputChannel.isEmpty()) {
            String raw = result.content() == null ? "" : result.content();
            Object outputVal =
                    config.parseJsonOutput()
                            ? tryParseJson(config.nodeId(), runId, raw, config.outputSchema())
                            : raw;
            writes.put(outputChannel, outputVal);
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
            writes.put(LlmNodeContract.CHANNEL_PENDING_TOOL_CALLS, calls);
        }
        return new StateUpdate(writes);
    }

    private static Object tryParseJson(
            String nodeId,
            @Nullable String runId,
            String raw,
            @Nullable Map<String, Object> outputSchema) {
        String candidate = stripMarkdownCodeFence(raw);
        if (candidate.isEmpty()) {
            return raw;
        }
        char first = candidate.charAt(0);
        if (first != '{' && first != '[') {
            return raw;
        }
        try {
            Object parsed = JacksonConfig.sharedJsonMapper().readValue(candidate, Object.class);
            if (parsed instanceof Map<?, ?> parsedMap && outputSchema != null) {
                warnIfSchemaMismatch(parsedMap, outputSchema, nodeId, runId);
            }
            return parsed;
        } catch (JsonProcessingException e) {
            log.warn(
                    "llm_node_json_parse_failed node_id={} run_id={} err_type={}",
                    nodeId,
                    runId == null ? "" : runId,
                    e.getClass().getSimpleName());
            return raw;
        }
    }

    private static void warnIfSchemaMismatch(
            Map<?, ?> parsedMap,
            Map<String, Object> outputSchema,
            String nodeId,
            @Nullable String runId) {
        String safeRunId = runId == null ? "" : runId;
        if (outputSchema.get("required") instanceof List<?> requiredFields) {
            for (Object field : requiredFields) {
                if (field instanceof String key && !parsedMap.containsKey(key)) {
                    log.warn(
                            "llm_node_schema_mismatch node_id={} run_id={} reason=missing_required"
                                    + " field={}",
                            nodeId,
                            safeRunId,
                            key);
                }
            }
        }
        if (!(outputSchema.get("properties") instanceof Map<?, ?> properties)) {
            return;
        }
        for (Map.Entry<?, ?> entry : properties.entrySet()) {
            if (!(entry.getKey() instanceof String field)
                    || !(entry.getValue() instanceof Map<?, ?> propSchema)
                    || !(propSchema.get("enum") instanceof List<?> allowedValues)) {
                continue;
            }
            Object actual = parsedMap.get(field);
            if (actual != null && !allowedValues.contains(actual)) {
                log.warn(
                        "llm_node_schema_mismatch node_id={} run_id={} reason=enum_mismatch"
                                + " field={}",
                        nodeId,
                        safeRunId,
                        field);
            }
        }
    }

    private static String stripMarkdownCodeFence(@Nullable String text) {
        if (text == null) {
            return "";
        }
        String trimmed = text.trim();
        if (!trimmed.startsWith("```")) {
            return trimmed;
        }
        int firstNewline = trimmed.indexOf('\n');
        if (firstNewline < 0) {
            return trimmed;
        }
        int closingFence = trimmed.lastIndexOf("```");
        if (closingFence <= firstNewline) {
            return trimmed;
        }
        return trimmed.substring(firstNewline + 1, closingFence).trim();
    }

    private static void reportTelemetry(
            NodeContext ctx, LlmStreamResult result, @Nullable Long ttftMs) {
        if (ctx.telemetryCollector() == null || result == null) {
            return;
        }
        var usage = result.usage();
        int inputTokens = usage != null && usage.inputTokens() != null ? usage.inputTokens() : 0;
        int cachedTokens =
                usage != null && usage.cachedInputTokens() != null ? usage.cachedInputTokens() : 0;
        int outputTokens =
                usage != null && usage.outputTokens() != null ? usage.outputTokens() : 0;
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
            String systemPrompt,
            String inputChannel,
            List<String> inputChannels,
            NodeStateView state,
            @Nullable Integer maxInputChars) {
        List<CanonicalHistoryEntry> history = extractHistory(state);
        if (!history.isEmpty()) {
            WorkingContextView working = extractWorkingContext(state);
            return CONTEXT_PROJECTOR.project(systemPrompt, "", working, history);
        }
        List<LlmMessage> messages = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            messages.add(LlmMessage.ofText(LlmRole.SYSTEM, systemPrompt));
        }
        String userInput = resolveUserInput(inputChannel, inputChannels, state);
        if (maxInputChars != null && userInput.length() > maxInputChars) {
            userInput = userInput.substring(0, maxInputChars);
        }
        messages.add(LlmMessage.ofText(LlmRole.USER, userInput));
        return messages;
    }

    private static String resolveUserInput(
            String inputChannel, List<String> inputChannels, NodeStateView state) {
        Map<String, Object> inputPayload = state.inputPayload();
        if (!inputChannels.isEmpty()) {
            Map<String, Object> selected = new LinkedHashMap<>();
            for (String channelName : inputChannels) {
                Object val = state.get(channelName);
                if (!isNonEmptyValue(val) && inputPayload != null) {
                    val = inputPayload.get(channelName);
                }
                if (isNonEmptyValue(val)) {
                    selected.put(channelName, val);
                }
            }
            if (!selected.isEmpty()) {
                return formatInputValue(selected);
            }
            return formatInputPayload(inputPayload);
        }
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

    private static String str(@Nullable Object value) {
        return value instanceof String s ? s.trim() : "";
    }

    private static List<String> extractStringList(@Nullable Object value) {
        if (!(value instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof String s && !s.isBlank()) {
                result.add(s.trim());
            }
        }
        return List.copyOf(result);
    }

    @Nullable
    private static Integer extractPositiveInt(@Nullable Object value) {
        if (!(value instanceof Number number)) {
            return null;
        }
        double asDouble = number.doubleValue();
        if (!Double.isFinite(asDouble)
                || asDouble != Math.rint(asDouble)
                || asDouble <= 0
                || asDouble > Integer.MAX_VALUE) {
            return null;
        }
        return number.intValue();
    }

    private record LlmNodeConfig(
            String nodeId,
            String modelProfileId,
            String promptVersionId,
            String systemPromptInline,
            String inputChannel,
            List<String> inputChannels,
            String outputChannel,
            String reasoningEffort,
            boolean streamEnabled,
            @Nullable Map<String, Object> outputSchema,
            boolean parseJsonOutput,
            @Nullable Integer maxInputChars) {}
}
