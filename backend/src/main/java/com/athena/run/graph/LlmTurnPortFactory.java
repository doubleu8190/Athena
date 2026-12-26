package com.athena.run.graph;

import com.athena.common.execution.ExecutionControl;
import com.athena.common.execution.ExecutionStopReason;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.runtime.StreamMode;
import com.athena.graph.topology.ConversationGraphFactory.LlmTurnPort;
import com.athena.graph.topology.ConversationGraphFactory.LlmTurnResponse;
import com.athena.llm.client.LlmClient;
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
            if (!ctx.effectivePolicy().allowsModel(profile.id())
                    && !ctx.effectivePolicy().allowsModel(profile.model())) {
                throw new GraphExecutionException(
                        "model_not_allowed",
                        "CapabilityPolicy forbids model profile: " + profile.id());
            }
            var effort = options.model().reasoningEffort();
            if (effort != null && !ctx.effectivePolicy().allowsReasoningEffort(effort.name())) {
                throw new GraphExecutionException(
                        "reasoning_effort_not_allowed",
                        "CapabilityPolicy forbids reasoning effort: " + effort.name());
            }
            long startNs = System.nanoTime();
            long[] ttftMs = { -1L };
            LlmRequest request = LlmRequest.builder()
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
            LlmStreamListener listener = emitDeltas
                    ? new LlmStreamListener() {
                        @Override
                        public void onContentDelta(String delta) {
                            if (ttftMs[0] < 0L) {
                                ttftMs[0] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
                            }
                            ctx.streamSink().emit(
                                    StreamMode.MESSAGES,
                                    "text_delta",
                                    ctx.checkpointNs(),
                                    ctx.superstep(),
                                    "llm_node",
                                    Map.of("text", delta));
                        }

                        @Override
                        public void onReasoningDelta(String delta) {
                            ctx.streamSink().emit(
                                    StreamMode.MESSAGES,
                                    "reasoning_delta",
                                    ctx.checkpointNs(),
                                    ctx.superstep(),
                                    "llm_node",
                                    Map.of("text", delta));
                        }
                    }
                    : new LlmStreamListener() {
                    };
            ExecutionControl executionControl = new ExecutionControl() {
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
            LlmStreamResult result = llmClient.stream(profile, request, listener, executionControl);
            return new LlmTurnResponse(
                    result.content(),
                    result.reasoningContent(),
                    result.toolCalls(),
                    result.usage(),
                    ttftMs[0] >= 0L ? ttftMs[0] : null);
        };
    }
}
