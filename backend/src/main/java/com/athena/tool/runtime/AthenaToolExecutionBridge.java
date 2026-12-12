package com.athena.tool.runtime;

import com.athena.run.entity.RunEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.service.RunSnapshotService;
import com.athena.run.worker.RunExecutionOptions.ToolOptions;
import com.athena.run.worker.ToolExecutionBridge;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.ToolProvider.ToolDescriptor;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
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

    private final List<ToolProvider> orderedProviders;
    private final List<ToolProvider> routingProviders;
    private final RunMapper runMapper;
    private final RunSnapshotService runSnapshotService;

    public AthenaToolExecutionBridge(
            List<ToolProvider> providers,
            RunMapper runMapper,
            RunSnapshotService runSnapshotService) {
        List<ToolProvider> sorted =
                providers.stream().sorted(Comparator.comparingInt(ToolProvider::order)).toList();
        this.orderedProviders = sorted;
        this.routingProviders =
                sorted.stream()
                        .sorted(Comparator.comparing(ToolProvider::isFallback))
                        .toList();
        this.runMapper = runMapper;
        this.runSnapshotService = runSnapshotService;
    }

    @Override
    public List<Map<String, Object>> listToolsForRun(RunEntity run, ToolOptions options) {
        if (run == null || run.getOwnerId() == null || run.getOwnerId().isBlank()) {
            return List.of();
        }
        ToolOptions effectiveOptions = options != null ? options : ToolOptions.DEFAULT;
        List<ToolDescriptor> descriptors = new ArrayList<>();
        for (ToolProvider provider : orderedProviders) {
            descriptors.addAll(provider.listTools(run, effectiveOptions));
        }

        int depth = run.getDepth() != null ? run.getDepth() : 0;
        if (depth < SubagentModels.MAX_SUBAGENT_DEPTH) {
            return descriptors.stream().map(ToolDescriptor::definition).toList();
        }

        Set<String> allowedIds = resolveSubagentAllowedToolIds(run);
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
    public PreparedToolCall prepareToolCall(RunEntity run, ToolExecutionContext context) {
        if (context == null || context.toolName() == null || context.toolName().isBlank()) {
            return PreparedToolCall.failed(
                    null,
                    "builtin",
                    false,
                    ToolExecutionResult.error("tool_unavailable", "工具名称无效。"));
        }
        String name = context.toolName().trim();
        RunEntity currentRun = resolveAndHydrateRun(run, context.runId());
        boolean isSubagentRun =
                currentRun != null
                        && currentRun.getDepth() != null
                        && currentRun.getDepth() > 0;
        if (isSubagentRun && SubagentModels.FORBIDDEN_TOOL_IDS.contains(name)) {
            return PreparedToolCall.failed(
                    SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID,
                    "builtin",
                    false,
                    ToolExecutionResult.error("subagent_tool_forbidden", "子智能体禁止嵌套委派。"));
        }
        Set<String> subagentAllowedIds =
                isSubagentRun ? resolveSubagentAllowedToolIds(currentRun) : Set.of();

        for (ToolProvider provider : routingProviders) {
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
        ToolOptions options =
                executionContext != null && executionContext.options() != null
                        ? executionContext.options()
                        : ToolOptions.DEFAULT;
        if (options.interceptor() != null) {
            try {
                ToolExecutionResult intercepted =
                        options.interceptor()
                                .intercept(
                                        prepared.normalizedName(),
                                        prepared.arguments(),
                                        prepared.interceptTarget());
                if (intercepted != null) {
                    return intercepted;
                }
            } catch (IllegalArgumentException ex) {
                String code =
                        ex.getMessage() != null && !ex.getMessage().isBlank()
                                ? ex.getMessage()
                                : "tool_interceptor_invalid";
                return ToolExecutionResult.error(code, "工具拦截规则配置无效。");
            }
        }
        return prepared.action().invoke(executionContext, null);
    }

    @Override
    public ToolExecutionResult executeToolCall(RunEntity run, ToolExecutionContext context) {
        PreparedToolCall prepared = prepareToolCall(run, context);
        return executePreparedToolCall(prepared, context);
    }

    private RunEntity resolveAndHydrateRun(RunEntity runOverride, String runId) {
        RunEntity currentRun =
                runOverride != null
                        ? runOverride
                        : (runId != null ? runMapper.selectById(runId) : null);
        if (currentRun != null && currentRun.getModelSnapshot() == null) {
            runSnapshotService.hydrate(currentRun);
        }
        return currentRun;
    }

    private static Set<String> resolveSubagentAllowedToolIds(RunEntity run) {
        if (run == null
                || run.getToolSnapshot() == null
                || run.getToolSnapshot().allowedToolIds() == null) {
            return Set.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (String item : run.getToolSnapshot().allowedToolIds()) {
            if (item != null && !item.isBlank()) {
                ids.add(item.trim());
            }
        }
        return Set.copyOf(ids);
    }
}
