package com.athena.conversation.nodes;

import com.athena.graph.core.NodeContext;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.service.ModelProfileService;
import java.util.List;
import java.util.Optional;
import org.springframework.lang.Nullable;

/**
 * 声明式 LLM 节点的运行时依赖载体，封装模型客户端、配置服务与运行时绑定。
 */
public record LlmNodeRuntime(
        String sessionId,
        String defaultModelProfileId,
        LlmClient llmClient,
        ModelProfileService modelProfileService,
        @Nullable RuntimeBindings bindings) {

    /**
     * 声明式 LLM 节点的外部运行时绑定契约，负责按需解析提示词内容与可用工具定义。
     */
    public interface RuntimeBindings {

        /**
         * 根据提示词版本标识解析对应的系统提示词文本。
         *
         * @param promptVersionId 提示词版本标识
         * @return 命中且非空时返回提示词内容，否则返回 {@link Optional#empty()}
         */
        Optional<String> resolvePromptContent(String promptVersionId);

        /**
         * 根据当前节点执行上下文解析可用工具定义列表。
         *
         * @param context 当前节点执行上下文
         * @return 可用工具定义列表，无可用工具时返回空列表
         */
        List<LlmToolDefinition> resolveToolDefinitions(NodeContext context);
    }
}
