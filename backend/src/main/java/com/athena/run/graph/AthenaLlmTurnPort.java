package com.athena.run.graph;

import com.athena.common.execution.ExecutionControl;
import com.athena.common.execution.ExecutionStopReason;
import com.athena.conversation.workflow.ConversationGraphFactory.LlmTurnPort;
import com.athena.conversation.workflow.ConversationGraphFactory.LlmTurnResponse;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.NodeContext;
import com.athena.graph.runtime.StreamMode;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRequest;
import com.athena.llm.client.LlmStreamListener;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmToolChoice;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.enums.ReasoningEffort;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.run.worker.RunExecutionOptions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.lang.Nullable;

/**
 * 图运行时 LLM 单轮调用端口实现，负责策略校验、请求装配、流式调用与可选增量事件上报。
 */
public final class AthenaLlmTurnPort implements LlmTurnPort {

    private static final String NODE_LLM = "llm_node";
    private static final String ERROR_MODEL_NOT_ALLOWED = "model_not_allowed";
    private static final String ERROR_REASONING_EFFORT_NOT_ALLOWED = "reasoning_effort_not_allowed";
    private static final String EVENT_TEXT_DELTA = "text_delta";
    private static final String EVENT_REASONING_DELTA = "reasoning_delta";
    private static final String PAYLOAD_KEY_TEXT = "text";
    private static final LlmStreamListener NOOP_LISTENER = new LlmStreamListener() {};

    private final LlmClient llmClient;
    private final TurnRequestContext context;
    private final boolean emitDeltas;

    private AthenaLlmTurnPort(LlmClient llmClient, TurnRequestContext context, boolean emitDeltas) {
        this.llmClient = llmClient;
        this.context = context;
        this.emitDeltas = emitDeltas;
    }

    /**
     * 创建开启流式增量事件上报的 LLM 轮次端口（用于主会话流式输出）。
     *
     * @param llmClient LLM 客户端
     * @param context   单轮请求上下文
     * @return 上报增量事件的端口实例
     */
    public static AthenaLlmTurnPort streaming(LlmClient llmClient, TurnRequestContext context) {
        return new AthenaLlmTurnPort(llmClient, context, true);
    }

    /**
     * 创建静默执行的 LLM 轮次端口（不上报增量事件，用于子代理等后台场景）。
     *
     * @param llmClient LLM 客户端
     * @param context   单轮请求上下文
     * @return 静默端口实例
     */
    public static AthenaLlmTurnPort silent(LlmClient llmClient, TurnRequestContext context) {
        return new AthenaLlmTurnPort(llmClient, context, false);
    }

    /**
     * 执行单轮 LLM 调用并返回汇总响应与首字延迟。
     *
     * @param messages 投影后的消息列表
     * @param ctx      当前节点上下文
     * @return 本轮 LLM 响应
     * @throws GraphExecutionException 当模型或推理强度被当前能力策略禁止时抛出
     */
    @Override
    public LlmTurnResponse invoke(List<LlmMessage> messages, NodeContext ctx) {
        validatePolicy(ctx);
        LlmRequest request = buildRequest(messages);
        DeltaEmittingListener deltaListener = emitDeltas
                ? new DeltaEmittingListener(ctx, System.nanoTime())
                : null;
        LlmStreamListener listener = deltaListener != null ? deltaListener : NOOP_LISTENER;
        LlmStreamResult result = llmClient.stream(context.profile(), request, listener, toExecutionControl(ctx));
        return new LlmTurnResponse(
                result.content(),
                result.reasoningContent(),
                result.toolCalls(),
                result.usage(),
                deltaListener != null ? deltaListener.ttftMs() : null);
    }

    private void validatePolicy(NodeContext ctx) {
        RuntimeModelProfile profile = context.profile();
        if (!ctx.effectivePolicy().modelPolicy().allowsModel(profile.id())
                && !ctx.effectivePolicy().modelPolicy().allowsModel(profile.model())) {
            throw new GraphExecutionException(
                    ERROR_MODEL_NOT_ALLOWED,
                    "CapabilityPolicy forbids model profile: " + profile.id());
        }
        ReasoningEffort effort = context.options().model().reasoningEffort();
        if (effort != null && !ctx.effectivePolicy().modelPolicy().allowsReasoningEffort(effort.name())) {
            throw new GraphExecutionException(
                    ERROR_REASONING_EFFORT_NOT_ALLOWED,
                    "CapabilityPolicy forbids reasoning effort: " + effort.name());
        }
    }

    private LlmRequest buildRequest(List<LlmMessage> messages) {
        List<LlmToolDefinition> tools = context.tools();
        RunExecutionOptions options = context.options();
        return LlmRequest.builder()
                .messages(messages)
                .tools(tools)
                .toolChoice(tools.isEmpty() ? LlmToolChoice.NONE : LlmToolChoice.AUTO)
                .maxTokens(options.model().maxTokens())
                .temperature(options.model().temperature())
                .topP(options.model().topP())
                .reasoningEffort(options.model().reasoningEffort())
                .promptCacheKey(context.promptCacheKey())
                .sessionId(context.sessionId())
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

    /**
     * 单轮 LLM 调用所需的静态上下文参数。
     *
     * @param sessionId      会话标识
     * @param profile        运行时模型配置与凭据
     * @param tools          可用工具定义列表
     * @param options        运行执行选项
     * @param promptCacheKey 提示词缓存键
     */
    public record TurnRequestContext(
            String sessionId,
            RuntimeModelProfile profile,
            List<LlmToolDefinition> tools,
            RunExecutionOptions options,
            String promptCacheKey) {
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
                    EVENT_TEXT_DELTA,
                    ctx.checkpointNs(),
                    ctx.superstep(),
                    NODE_LLM,
                    Map.of(PAYLOAD_KEY_TEXT, delta));
        }

        @Override
        public void onReasoningDelta(String delta) {
            ctx.streamSink().emit(
                    StreamMode.MESSAGES,
                    EVENT_REASONING_DELTA,
                    ctx.checkpointNs(),
                    ctx.superstep(),
                    NODE_LLM,
                    Map.of(PAYLOAD_KEY_TEXT, delta));
        }

        @Nullable
        Long ttftMs() {
            return ttftMs >= 0L ? ttftMs : null;
        }
    }
}
