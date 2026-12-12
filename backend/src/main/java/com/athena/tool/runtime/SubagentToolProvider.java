package com.athena.tool.runtime;

import com.athena.run.entity.RunEntity;
import com.athena.run.worker.RunExecutionOptions.ToolOptions;
import com.athena.run.worker.ToolExecutionBridge.PreparedToolCall;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionContext;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.run.worker.ToolExecutionBridge.ToolInterceptTarget;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.model.SubagentModels;
import com.athena.subagent.service.SubagentService;
import com.athena.tool.runtime.ToolArgumentsValidator.ValidationResult;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 子智能体委派工具提供者（dispatch_subagents）。
 */
@Component
public class SubagentToolProvider implements ToolProvider {

    private static final Map<String, Object> SCHEMA_DISPATCH_SUBAGENTS =
            Map.of(
                    "type",
                    "object",
                    "properties",
                    Map.of(
                            "subagent_slug",
                            Map.of("type", "string", "minLength", 1),
                            "task",
                            Map.of("type", "string", "minLength", 1)),
                    "required",
                    List.of("subagent_slug", "task"),
                    "additionalProperties",
                    false);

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
    public List<ToolDescriptor> listTools(RunEntity run, ToolOptions options) {
        int depth = run.getDepth() != null ? run.getDepth() : 0;
        if (depth >= SubagentModels.MAX_SUBAGENT_DEPTH) {
            return List.of();
        }
        List<SubagentEntity> visibleSubagents =
                subagentService.listEnabledSubagentsForUser(run.getOwnerId()).stream()
                        .filter(agent -> options.allowsSubagent(agent.getId()))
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
            String subDesc = truncateHint(sa.getDescription(), 80);
            if (!subDesc.isBlank()) {
                subHint.append("：").append(subDesc);
            }
            subHint.append("）");
        }
        return List.of(
                new ToolDescriptor(
                        SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID,
                        SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME,
                        ToolProvider.buildFunctionTool(
                                SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME,
                                subHint.toString(),
                                SCHEMA_DISPATCH_SUBAGENTS)));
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
    public PreparedToolCall prepare(
            RunEntity run,
            ToolExecutionContext context,
            boolean isSubagentRun,
            Set<String> subagentAllowedToolIds) {
        String name = context.toolName().trim();
        if (isSubagentRun
                && !ToolProvider.isToolAllowedForSubagent(
                        subagentAllowedToolIds, SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID, name)) {
            return PreparedToolCall.failed(
                    SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID,
                    "builtin",
                    false,
                    ToolExecutionResult.error("subagent_tool_forbidden", "子智能体无权调用未授权工具: " + name));
        }
        ValidationResult validation =
                argumentsValidator.parseAndValidate(context.argumentsJson(), SCHEMA_DISPATCH_SUBAGENTS);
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
                                "subagent_async_dispatch_required",
                                "子智能体委派须由异步 RunExecutor 调度执行。"));
    }

    private static String truncateHint(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        String normalized = text.replace('\n', ' ').replace('\r', ' ').trim();
        if (normalized.length() <= maxLen) {
            return normalized;
        }
        return normalized.substring(0, maxLen) + "...";
    }
}
