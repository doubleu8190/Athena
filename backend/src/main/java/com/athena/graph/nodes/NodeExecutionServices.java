package com.athena.graph.nodes;

import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.middleware.tool.ToolInterceptorChain;
import com.athena.graph.middleware.tool.ToolInvocation;
import com.athena.common.store.GraphStore;
import com.athena.common.store.StoreAccessContext;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.service.ModelProfileService;
import com.athena.sandbox.SandboxExecutionClient;
import com.athena.systemprompt.mapper.SystemPromptVersionMapper;
import com.athena.systemprompt.service.SystemPromptService;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRunView;
import java.util.Optional;
import java.util.function.Function;

public record NodeExecutionServices(
        GraphRunEntity run,
        LlmClient llmClient,
        ModelProfileService modelProfileService,
        SystemPromptService systemPromptService,
        SystemPromptVersionMapper systemPromptVersionMapper,
        ToolExecutionBridge toolBridge,
        ToolInterceptorChain toolInterceptorChain,
        ToolInvocationBuilder toolInvocationBuilder,
        ToolRunView toolRunView,
        ToolOptions toolOptions,
        GraphArtifactStore artifactStore,
        GraphStore graphStore,
        StoreAccessContext storeAccessContext,
        SandboxExecutionClient sandboxClient,
        Function<String, Optional<CompiledGraph>> subgraphResolver) {

    @FunctionalInterface
    public interface ToolInvocationBuilder {
        ToolInvocation build(LlmToolCall call, int seq, com.athena.graph.core.NodeContext ctx);
    }

    public static final ScopedValue<NodeExecutionServices> CURRENT = ScopedValue.newInstance();

    public static Optional<NodeExecutionServices> current() {
        return CURRENT.isBound() ? Optional.ofNullable(CURRENT.get()) : Optional.empty();
    }

    public static NodeExecutionServices requireCurrent() {
        if (!CURRENT.isBound() || CURRENT.get() == null) {
            throw new IllegalStateException("NodeExecutionServices is not bound in current ScopedValue");
        }
        return CURRENT.get();
    }
}
