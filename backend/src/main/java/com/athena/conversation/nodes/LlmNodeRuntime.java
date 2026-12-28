package com.athena.conversation.nodes;

import com.athena.graph.core.NodeContext;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.service.ModelProfileService;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * 声明式 LLM 节点的运行时依赖载体，封装模型客户端、配置服务与提示词/工具解析函数。
 */
public record LlmNodeRuntime(
        String sessionId,
        String defaultModelProfileId,
        LlmClient llmClient,
        ModelProfileService modelProfileService,
        Function<String, Optional<String>> promptContentResolver,
        Function<NodeContext, List<LlmToolDefinition>> toolDefinitionsResolver) {
}
