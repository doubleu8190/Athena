package com.athena.tool.runtime;

import com.athena.common.JsonSchemaArgumentsValidator.ValidationOutcome;
import com.athena.config.JsonSchemas;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.model.SubagentModels;
import com.athena.subagent.service.SubagentService;
import com.athena.tool.pipeline.ToolSideEffectLevels;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptTarget;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** 子智能体委派工具提供者（dispatch_subagents）。 */
@Component
public class SubagentToolProvider implements ToolProvider {

    private static final Map<String, Object> SCHEMA_DISPATCH_SUBAGENTS =
            JsonSchemas.parseObject(
                    """
                    {
                      "type": "object",
                      "properties": {
                        "subagent_slug": {"type": "string", "minLength": 1},
                        "task": {"type": "string", "minLength": 1}
                      },
                      "required": ["subagent_slug", "task"],
                      "additionalProperties": false
                    }\
                    """);

    private final SubagentService subagentService;
    private final ToolArgumentsValidator argumentsValidator;

    public SubagentToolProvider(
            SubagentService subagentService, ToolArgumentsValidator argumentsValidator) {
        this.subagentService = subagentService;
        this.argumentsValidator = argumentsValidator;
    }

    @Override
    public int order() {
        return 50;
    }

    @Override
    public List<ToolDescriptor> listTools(ToolRunView run, ToolOptions options) {
        int maxDepth = SubagentModels.resolveMaxSubagentDepth(run.effectiveCapabilityPolicy());
        if (run.effectiveDepth() >= maxDepth) {
            return List.of();
        }
        boolean knowledgeDisabled =
                run.knowledgeBaseIds() != null && run.knowledgeBaseIds().isEmpty();
        List<SubagentEntity> visibleSubagents =
                subagentService.listEnabledSubagentsForUser(run.ownerId()).stream()
                        .filter(agent -> options.allowsSubagent(agent.getId()))
                        .filter(agent -> isSubagentAllowed(agent, knowledgeDisabled))
                        .toList();
        if (visibleSubagents.isEmpty()) {
            return List.of();
        }
        StringBuilder subHint =
                new StringBuilder(
                        "委派任务给专业子智能体异步执行（可在同一轮中发起多个委派并发执行；单轮最多并发 "
                                + SubagentModels.MAX_SUBAGENTS_PER_ROUND
                                + " 个，单次任务累计最多 "
                                + SubagentModels.MAX_SUBAGENTS_PER_RUN
                                + " 个）。可用子智能体: ");
        for (int i = 0; i < visibleSubagents.size(); i++) {
            SubagentEntity sa = visibleSubagents.get(i);
            if (i > 0) {
                subHint.append("；");
            }
            subHint.append(sa.getSlug()).append("（").append(sa.getName());
            String subDesc = ToolProvider.truncateHint(sa.getDescription(), 80);
            if (!subDesc.isBlank()) {
                subHint.append("：").append(subDesc);
            }
            subHint.append("）");
        }
        return List.of(
                new ToolDescriptor(
                        SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID,
                        SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME,
                        new LlmToolDefinition(
                                SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME,
                                subHint.toString(),
                                SCHEMA_DISPATCH_SUBAGENTS),
                        false,
                        false,
                        ToolSideEffectLevels.WRITE));
    }

    @Override
    public boolean supports(String toolName) {
        if (toolName == null) {
            return false;
        }
        String trimmed = toolName.trim();
        return SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID.equals(trimmed)
                || SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME.equals(trimmed);
    }

    @Override
    public PreparedToolCall prepare(ToolRunView run, ToolExecutionContext context) {
        String name = context.toolName().trim();
        ValidationOutcome validation =
                argumentsValidator.parseAndValidate(
                        context.argumentsJson(), SCHEMA_DISPATCH_SUBAGENTS);
        if (!validation.valid()) {
            return PreparedToolCall.failed(
                    SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID,
                    "builtin",
                    false,
                    ToolExecutionResult.error("tool_arguments_invalid", validation.errorMessage()));
        }
        return PreparedToolCall.ready(
                name,
                SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID,
                "builtin",
                false,
                false,
                ToolInterceptTarget.BUILTIN,
                validation.arguments(),
                null,
                (execCtx, remainingTimeout) ->
                        ToolExecutionResult.error(
                                "subagent_async_dispatch_required", "子智能体委派须由图引擎动态子图节点调度执行。"));
    }

    private static boolean isSubagentAllowed(SubagentEntity agent, boolean knowledgeDisabled) {
        if (knowledgeDisabled
                && SubagentModels.BUILTIN_RAG_SUBAGENT_SLUG.equals(agent.getSlug())) {
            return false;
        }
        return true;
    }
}
