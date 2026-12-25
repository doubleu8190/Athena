package com.athena.tool.runtime;

import com.athena.graph.core.CapabilityPolicy;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.ToolProvider.ToolDescriptor;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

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

    @Override
    public List<ToolDescriptor> listDescriptorsForRun(ToolRunView run, ToolOptions options) {
        if (run == null || run.ownerId() == null || run.ownerId().isBlank()) {
            return List.of();
        }
        ToolOptions effectiveOptions = options != null ? options : ToolOptions.DEFAULT;
        List<ToolDescriptor> descriptors = new ArrayList<>();
        for (ToolProvider provider : providers) {
            descriptors.addAll(provider.listTools(run, effectiveOptions));
        }
        CapabilityPolicy policy = run.effectiveCapabilityPolicy();
        return descriptors.stream()
                .filter(descriptor -> policy.allowsTool(descriptor.toAccessQuery()))
                .toList();
    }

    @Override
    public Optional<ToolDescriptor> findDescriptor(
            ToolRunView run, String toolName, ToolOptions options) {
        if (run == null || toolName == null || toolName.isBlank()) {
            return Optional.empty();
        }
        String normalized = toolName.trim();
        ToolOptions effectiveOptions = options != null ? options : ToolOptions.DEFAULT;
        for (ToolProvider provider : providers) {
            if (!provider.supports(normalized)) {
                continue;
            }
            for (ToolDescriptor desc : provider.listTools(run, effectiveOptions)) {
                if (normalized.equals(desc.functionName()) || normalized.equals(desc.toolId())) {
                    return Optional.of(desc);
                }
            }
        }
        return Optional.empty();
    }

    @Override
    public List<LlmToolDefinition> listToolsForRun(ToolRunView run, ToolOptions options) {
        return listDescriptorsForRun(run, options).stream()
                .map(ToolDescriptor::definition)
                .toList();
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
        if (isSubagentRun && SubagentModels.FORBIDDEN_TOOL_IDS.contains(name)) {
            return PreparedToolCall.failed(
                    SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID,
                    "builtin",
                    false,
                    ToolExecutionResult.error("subagent_tool_forbidden", "子智能体禁止嵌套委派。"));
        }

        if (currentRun != null) {
            PreparedToolCall denied = checkCapabilityPolicy(currentRun, context, name, isSubagentRun);
            if (denied != null) {
                return denied;
            }
        }

        for (ToolProvider provider : providers) {
            if (provider.supports(name)) {
                return provider.prepare(currentRun, context);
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

    private PreparedToolCall checkCapabilityPolicy(
            ToolRunView currentRun, ToolExecutionContext context, String name, boolean isSubagentRun) {
        ToolOptions options = context.options() != null ? context.options() : ToolOptions.DEFAULT;
        Optional<ToolDescriptor> matched = findDescriptor(currentRun, name, options);
        if (matched.isEmpty()) {
            return null;
        }
        ToolDescriptor desc = matched.get();
        if (currentRun.effectiveCapabilityPolicy().allowsTool(desc.toAccessQuery())) {
            return null;
        }
        String errorCode = isSubagentRun
                ? "subagent_tool_forbidden"
                : "main_agent_business_tool_forbidden";
        String message = isSubagentRun
                ? "子智能体无权调用未授权工具: " + name
                : "主对话仅可直接调用需要人工审批或用户输入的工具，其余业务工具请委派子智能体执行: " + name;
        return PreparedToolCall.failed(
                desc.toolId(),
                desc.serverId() != null ? "mcp" : "builtin",
                desc.requiresApproval(),
                ToolExecutionResult.error(errorCode, message));
    }
}
