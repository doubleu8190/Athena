package com.athena.run.graph;

import com.athena.common.execution.ExecutionControl;
import com.athena.common.execution.ExecutionStopReason;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.NodeContext;
import com.athena.graph.runtime.StreamMode;
import com.athena.conversation.workflow.ConversationGraphFactory.LlmTurnPort;
import com.athena.conversation.workflow.ConversationGraphFactory.LlmTurnResponse;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRequest;
import com.athena.llm.client.LlmStreamListener;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmToolChoice;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.run.worker.RunExecutionOptions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class LlmTurnPortFactory {

    private static final String NODE_LLM = "llm_node";
    private static final LlmStreamListener NOOP_LISTENER = new LlmStreamListener() {};

    private final LlmClient llmClient;

    @Autowired
    public LlmTurnPortFactory(LlmClient llmClient) {
        this.llmClient = llmClient;
    }

    public LlmTurnPort build(
            String sessionId,
            RuntimeModelProfile profile,
            List<LlmToolDefinition> tools,
            RunExecutionOptions options,
            String promptCacheKey,
            boolean emitDeltas) {
        return (messages, ctx) -> {
            validatePolicy(ctx, profile, options);
            LlmRequest request = buildRequest(sessionId, messages, tools, options, promptCacheKey);
            DeltaEmittingListener deltaListener = emitDeltas
                    ? new DeltaEmittingListener(ctx, System.nanoTime())
                    : null;
            LlmStreamListener listener = deltaListener != null ? deltaListener : NOOP_LISTENER;
            LlmStreamResult result = llmClient.stream(profile, request, listener, toExecutionControl(ctx));
            return new LlmTurnResponse(
                    result.content(),
                    result.reasoningContent(),
                    result.toolCalls(),
                    result.usage(),
                    deltaListener != null ? deltaListener.ttftMs() : null);
        };
    }

    private static void validatePolicy(
            NodeContext ctx, RuntimeModelProfile profile, RunExecutionOptions options) {
        if (!ctx.effectivePolicy().modelPolicy().allowsModel(profile.id())
                && !ctx.effectivePolicy().modelPolicy().allowsModel(profile.model())) {
            throw new GraphExecutionException(
                    "model_not_allowed",
                    "CapabilityPolicy forbids model profile: " + profile.id());
        }
        var effort = options.model().reasoningEffort();
        if (effort != null && !ctx.effectivePolicy().modelPolicy().allowsReasoningEffort(effort.name())) {
            throw new GraphExecutionException(
                    "reasoning_effort_not_allowed",
                    "CapabilityPolicy forbids reasoning effort: " + effort.name());
        }
    }

    private static LlmRequest buildRequest(
            String sessionId,
            List<LlmMessage> messages,
            List<LlmToolDefinition> tools,
            RunExecutionOptions options,
            String promptCacheKey) {
        return LlmRequest.builder()
                .messages(messages)
                .tools(tools)
                .toolChoice(tools.isEmpty() ? LlmToolChoice.NONE : LlmToolChoice.AUTO)
                .maxTokens(options.model().maxTokens())
                .temperature(options.model().temperature())
                .topP(options.model().topP())
                .reasoningEffort(options.model().reasoningEffort())
                .promptCacheKey(promptCacheKey)
                .sessionId(sessionId)
                .build();
    }

    private static ExecutionControl toExecutionControl(NodeContext ctx) {
        return new ExecutionControl() {
            @Override
            public boolean isCancelled() {
                return ctx.isCancelled();
            }

            @Override
            public ExecutionStopReason stopReason() {
                return ctx.isCancelled() ? ExecutionStopReason.USER_CANCELLED : ExecutionStopReason.NONE;
            }

            @Override
            public AutoCloseable bind(Runnable abortAction) {
                return ExecutionControl.NOOP_CLOSEABLE;
            }
        };
    }

    private static final class DeltaEmittingListener implements LlmStreamListener {

        private final NodeContext ctx;
        private final long startNs;
        private long ttftMs = -1L;

        private DeltaEmittingListener(NodeContext ctx, long startNs) {
            this.ctx = ctx;
            this.startNs = startNs;
        }

        @Override
        public void onContentDelta(String delta) {
            if (ttftMs < 0L) {
                ttftMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            }
            ctx.streamSink().emit(
                    StreamMode.MESSAGES,
                    "text_delta",
                    ctx.checkpointNs(),
                    ctx.superstep(),
                    NODE_LLM,
                    Map.of("text", delta));
        }

        @Override
        public void onReasoningDelta(String delta) {
            ctx.streamSink().emit(
                    StreamMode.MESSAGES,
                    "reasoning_delta",
                    ctx.checkpointNs(),
                    ctx.superstep(),
                    NODE_LLM,
                    Map.of("text", delta));
        }

        Long ttftMs() {
            return ttftMs >= 0L ? ttftMs : null;
        }
    }
}
