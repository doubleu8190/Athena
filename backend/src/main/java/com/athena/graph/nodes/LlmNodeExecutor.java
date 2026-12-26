package com.athena.graph.nodes;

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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class LlmNodeExecutor {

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
        RuntimeModelProfile profile = services.modelProfileService().resolveRuntimeCredentials(effectiveProfileId);
        String systemPrompt = resolveSystemPrompt(services, promptVersionId, systemPromptInline);
        List<LlmMessage> messages = buildMessages(systemPrompt, inputChannel, state);
        List<LlmToolDefinition> tools = resolveTools(services, ctx);

        LlmRequest.Builder reqBuilder = LlmRequest.builder()
                .messages(messages)
                .tools(tools)
                .sessionId(services.run().getSessionId());
        if (outputSchema != null && !outputSchema.isEmpty()) {
            reqBuilder.responseFormat(new LlmJsonSchemaFormat(nodeId + "_output", outputSchema, false));
        }

        LlmStreamListener listener = streamEnabled ? buildStreamListener(ctx, nodeId) : new LlmStreamListener() {};
        LlmStreamResult result = services.llmClient().stream(profile, reqBuilder.build(), listener);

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
        if (ctx.effectivePolicy().allowedTools() != null && ctx.effectivePolicy().allowedTools().isEmpty()) {
            return List.of();
        }
        return services.toolBridge().listToolsForRun(services.toolRunView(), services.toolOptions());
    }

    private static List<LlmMessage> buildMessages(
            String systemPrompt, String inputChannel, NodeStateView state) {
        List<LlmMessage> messages = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            messages.add(LlmMessage.ofText(LlmRole.SYSTEM, systemPrompt));
        }
        Object input = !inputChannel.isEmpty() ? state.get(inputChannel) : state.snapshot();
        messages.add(LlmMessage.ofText(LlmRole.USER, input == null ? "" : String.valueOf(input)));
        return messages;
    }

    private static LlmStreamListener buildStreamListener(NodeContext ctx, String nodeId) {
        return new LlmStreamListener() {
            @Override
            public void onContentDelta(String delta) {
                if (delta != null && !delta.isEmpty()) {
                    ctx.streamSink().emit(
                            StreamMode.MESSAGES, "text_delta", ctx.checkpointNs(), ctx.superstep(), nodeId, Map.of("text", delta));
                }
            }

            @Override
            public void onReasoningDelta(String delta) {
                if (delta != null && !delta.isEmpty()) {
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
