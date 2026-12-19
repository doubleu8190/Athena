package com.athena.tool.runtime;

import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.ToolProvider.ToolDescriptor;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * Athena 统一工具执行桥接器（@Primary）：聚合 ToolProvider、执行子智能体白名单过滤与拦截调度。
 */
@Component
@Primary
public class AthenaToolExecutionBridge implements ToolExecutionBridge {

    private final List<ToolProvider> providers;
    private final ToolRunResolver runResolver;

    public AthenaToolExecutionBridge(
            List<ToolProvider> providers,
            ToolRunResolver runResolver) {
        this.providers = providers.stream().sorted(Comparator.comparingInt(ToolProvider::order)).toList();
        this.runResolver = runResolver;
    }

    @SuppressWarnings("null")
    @Override
    public List<Map<String, Object>> listToolsForRun(ToolRunView run, ToolOptions options) {
        if (run == null || run.ownerId() == null || run.ownerId().isBlank()) {
            return List.of();
        }
        ToolOptions effectiveOptions = options != null ? options : ToolOptions.DEFAULT;
        List<ToolDescriptor> descriptors = new ArrayList<>();
        for (ToolProvider provider : providers) {
            descriptors.addAll(provider.listTools(run, effectiveOptions));
        }

        if (!run.isSubagentRun()) {
            return descriptors.stream()
                    .filter(descriptor -> MainAgentToolPolicy.allows(
                            descriptor.toolId(), descriptor.functionName()))
                    .map(ToolDescriptor::definition)
                    .toList();
        }

        if (run.effectiveDepth() < SubagentModels.MAX_SUBAGENT_DEPTH) {
            return descriptors.stream().map(ToolDescriptor::definition).toList();
        }

        Set<String> allowedIds = run.allowedToolIds();
        if (allowedIds.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> filtered = new ArrayList<>();
        for (ToolDescriptor descriptor : descriptors) {
            if (ToolProvider.isToolAllowedForSubagent(
                    allowedIds, descriptor.toolId(), descriptor.functionName())) {
                filtered.add(descriptor.definition());
            }
        }
        return filtered;
    }

    @Override
    public PreparedToolCall prepareToolCall(ToolRunView run, ToolExecutionContext context) {
        if (context == null || context.toolName() == null || context.toolName().isBlank()) {
            return PreparedToolCall.failed(
                    null,
                    "builtin",
                    false,
                    ToolExecutionResult.error("tool_unavailable", "工具名称无效。"));
        }
        String name = context.toolName().trim();
        ToolRunView currentRun = resolveRunView(run, context.runId());
        boolean isSubagentRun = currentRun != null && currentRun.isSubagentRun();
        if (currentRun != null
                && !isSubagentRun
                && !MainAgentToolPolicy.allowsName(name)) {
            return PreparedToolCall.failed(
                    null,
                    "builtin",
                    false,
                    ToolExecutionResult.error(
                            "main_agent_business_tool_forbidden",
                            "主对话不能直接调用业务工具，请通过 dispatch_subagents 委派子智能体执行。"));
        }
        if (isSubagentRun && SubagentModels.FORBIDDEN_TOOL_IDS.contains(name)) {
            return PreparedToolCall.failed(
                    SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID,
                    "builtin",
                    false,
                    ToolExecutionResult.error("subagent_tool_forbidden", "子智能体禁止嵌套委派。"));
        }
        Set<String> subagentAllowedIds = isSubagentRun ? currentRun.allowedToolIds() : Set.of();

        for (ToolProvider provider : providers) {
            if (provider.supports(name)) {
                return provider.prepare(currentRun, context, isSubagentRun, subagentAllowedIds);
            }
        }
        return PreparedToolCall.failed(
                null,
                "builtin",
                false,
                ToolExecutionResult.error("tool_unavailable", "未找到可用的工具提供者: " + name));
    }

    @Override
    public ToolExecutionResult executePreparedToolCall(
            PreparedToolCall prepared, ToolExecutionContext executionContext) {
        if (prepared == null) {
            return ToolExecutionResult.error("tool_unavailable", "工具调用尚未完成预检。");
        }
        if (!prepared.isValid()) {
            return prepared.validationError();
        }
        ToolOptions options = executionContext != null && executionContext.options() != null
                ? executionContext.options()
                : ToolOptions.DEFAULT;
        if (options.interceptor() != null) {
            try {
                ToolExecutionResult intercepted = options.interceptor()
                        .intercept(
                                prepared.normalizedName(),
                                prepared.arguments(),
                                prepared.interceptTarget());
                if (intercepted != null) {
                    return intercepted;
                }
            } catch (IllegalArgumentException ex) {
                String code = ex.getMessage() != null && !ex.getMessage().isBlank()
                        ? ex.getMessage()
                        : "tool_interceptor_invalid";
                return ToolExecutionResult.error(code, "工具拦截规则配置无效。");
            }
        }
        return prepared.action().invoke(executionContext, null);
    }

    @Override
    public ToolExecutionResult executeToolCall(ToolRunView run, ToolExecutionContext context) {
        PreparedToolCall prepared = prepareToolCall(run, context);
        return executePreparedToolCall(prepared, context);
    }

    private ToolRunView resolveRunView(ToolRunView runOverride, String runId) {
        if (runOverride != null) {
            return runOverride;
        }
        if (runId == null || runId.isBlank() || runResolver == null) {
            return null;
        }
        return runResolver.resolveByRunId(runId).orElse(null);
    }
}
