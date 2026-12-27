package com.athena.graph.nodes;

import com.athena.config.JacksonConfig;
import com.athena.graph.context.CanonicalHistoryChannel;
import com.athena.graph.context.CanonicalHistoryEntry;
import com.athena.graph.context.ContextCompactionNode;
import com.athena.graph.context.ContextProjector;
import com.athena.graph.context.WorkingContextView;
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
import com.athena.systemprompt.entity.SystemPromptVersionEntity;
import com.athena.tool.runtime.ToolRunView;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class LlmNodeExecutor {

    private static final ContextProjector CONTEXT_PROJECTOR = new ContextProjector();

    private LlmNodeExecutor() {
    }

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
        Map<String, Object> outputSchema = cfg.get("output_schema") instanceof Map<?, ?> m
                ? (Map<String, Object>) m
                : null;
        return (state, ctx) -> execute(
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
        NodeExecutionServices services = NodeExecutionServices.current().orElse(null);
        if (services == null || services.llmClient() == null || services.modelProfileService() == null) {
            return new StateUpdate(Map.of());
        }
        String effectiveProfileId = !modelProfileId.isEmpty()
                ? modelProfileId
                : services.run().getModelProfileId();
        String effectiveReasoningEffort = !reasoningEffort.isEmpty()
                ? reasoningEffort
                : str(state.inputPayload().get("reasoning_effort"));
        validateLlmPolicy(ctx, effectiveProfileId, effectiveReasoningEffort);

        RuntimeModelProfile profile = services.modelProfileService().resolveRuntimeCredentials(effectiveProfileId);
        String overridePromptVersionId = str(state.inputPayload().get("override_prompt_version_id"));
        String effectivePromptVersionId = !overridePromptVersionId.isEmpty()
                ? overridePromptVersionId
                : promptVersionId;
        String systemPrompt = resolveSystemPrompt(services, effectivePromptVersionId, systemPromptInline);
        List<LlmMessage> messages = buildMessages(systemPrompt, inputChannel, state);
        List<LlmToolDefinition> tools = resolveTools(services, ctx);

        LlmRequest request = buildLlmRequest(
                nodeId, services, messages, tools, effectiveReasoningEffort, outputSchema);

        long startedAt = System.nanoTime();
        long[] ttftMs = new long[]{-1L};
        LlmStreamListener listener = buildStreamListener(ctx, nodeId, streamEnabled, startedAt, ttftMs);
        LlmStreamResult result = services.llmClient().stream(profile, request, listener);
        reportTelemetry(ctx, result, ttftMs[0] >= 0L ? ttftMs[0] : null);
        return buildOutcome(outputChannel, result);
    }

    private static void validateLlmPolicy(
            NodeContext ctx, String profileId, String reasoningEffort) {
        if (!ctx.effectivePolicy().modelPolicy().allowsModel(profileId)) {
            throw new GraphExecutionException(
                    "model_not_allowed",
                    "CapabilityPolicy forbids model profile: " + profileId);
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
            NodeExecutionServices services,
            List<LlmMessage> messages,
            List<LlmToolDefinition> tools,
            String reasoningEffort,
            Map<String, Object> outputSchema) {
        LlmRequest.Builder reqBuilder = LlmRequest.builder()
                .messages(messages)
                .tools(tools)
                .sessionId(services.run().getSessionId());
        if (!reasoningEffort.isEmpty()) {
            try {
                reqBuilder.reasoningEffort(
                        com.athena.llm.enums.ReasoningEffort.valueOf(reasoningEffort.toUpperCase()));
            } catch (IllegalArgumentException ignored) {
                // 忽略无法映射的 reasoning_effort 枚举值。
            }
        }
        if (outputSchema != null && !outputSchema.isEmpty()) {
            reqBuilder.responseFormat(new LlmJsonSchemaFormat(nodeId + "_output", outputSchema, false));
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
                calls.add(Map.of(
                        "call_id", tc.id(),
                        "tool_id", tc.name(),
                        "arguments_json", tc.argumentsJson().isEmpty() ? "{}" : tc.argumentsJson()));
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
        ctx.telemetryCollector().recordLlmUsage(
                ctx.taskId(), ttftMs, inputTokens, cachedTokens, outputTokens);
    }

    private static String resolveSystemPrompt(
            NodeExecutionServices services, String promptVersionId, String inlineFallback) {
        if (!promptVersionId.isEmpty() && services.systemPromptVersionMapper() != null) {
            SystemPromptVersionEntity version = services.systemPromptVersionMapper().selectById(promptVersionId);
            if (version != null && version.getContent() != null && !version.getContent().isBlank()) {
                return version.getContent();
            }
        }
        return inlineFallback;
    }

    private static List<LlmToolDefinition> resolveTools(NodeExecutionServices services, NodeContext ctx) {
        if (services.toolBridge() == null || services.toolRunView() == null || services.toolOptions() == null) {
            return List.of();
        }
        if (ctx.effectivePolicy().toolPolicy().allowedTools() != null
                && ctx.effectivePolicy().toolPolicy().allowedTools().isEmpty()) {
            return List.of();
        }
        ToolRunView base = services.toolRunView();
        ToolRunView scoped = new ToolRunView(
                base.ownerId(),
                base.sessionId(),
                base.depth(),
                base.allowedToolIds(),
                base.selectedSkillIds(),
                base.inputFileIds(),
                base.knowledgeBaseIds(),
                base.evalTrialId(),
                ctx.effectivePolicy());
        return services.toolBridge().listToolsForRun(scoped, services.toolOptions());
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
        Object input = !inputChannel.isEmpty() ? state.get(inputChannel) : state.snapshot();
        messages.add(LlmMessage.ofText(LlmRole.USER, input == null ? "" : String.valueOf(input)));
        return messages;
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
                result.add(JacksonConfig.sharedJsonMapper().convertValue(item, CanonicalHistoryEntry.class));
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
                    ctx.streamSink().emit(
                            StreamMode.MESSAGES, "text_delta", ctx.checkpointNs(), ctx.superstep(), nodeId, Map.of("text", delta));
                }
            }

            @Override
            public void onReasoningDelta(String delta) {
                if (ttftMs[0] < 0L) {
                    ttftMs[0] = Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L);
                }
                if (streamEnabled && delta != null && !delta.isEmpty()) {
                    ctx.streamSink().emit(
                            StreamMode.MESSAGES, "reasoning_delta", ctx.checkpointNs(), ctx.superstep(), nodeId, Map.of("text", delta));
                }
            }
        };
    }

    private static String str(Object value) {
        return value instanceof String s ? s.trim() : "";
    }
}
