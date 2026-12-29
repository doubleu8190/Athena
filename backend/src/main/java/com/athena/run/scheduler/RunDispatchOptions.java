package com.athena.run.scheduler;

import com.athena.run.worker.RunExecutionOptions;

import org.springframework.lang.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 图运行调度执行的强类型选项。
 *
 * @param executionOptions 单次运行的模型、提示词、工具与压缩参数；为 {@code null} 时回退为默认值
 * @param suppressRealtime 是否抑制实时事件推送
 * @param routingOverrides 运行时路由覆写参数；为 {@code null} 时视为空映射
 */
public record RunDispatchOptions(
        @Nullable RunExecutionOptions executionOptions,
        boolean suppressRealtime,
        @Nullable Map<String, Object> routingOverrides) {

    /** 默认调度选项。 */
    public static final RunDispatchOptions DEFAULT =
            new RunDispatchOptions(RunExecutionOptions.DEFAULT, false, Map.of());

    /** 规范化可空默认选项并拷贝路由覆写映射为不可变视图。 */
    public RunDispatchOptions {
        executionOptions =
                executionOptions == null ? RunExecutionOptions.DEFAULT : executionOptions;
        routingOverrides =
                routingOverrides == null || routingOverrides.isEmpty()
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(routingOverrides));
    }

    /**
     * 构造不含路由覆写参数的调度选项。
     *
     * @param executionOptions 单次运行的执行参数；可为 {@code null}
     * @param suppressRealtime 是否抑制实时事件推送
     */
    public RunDispatchOptions(
            @Nullable RunExecutionOptions executionOptions, boolean suppressRealtime) {
        this(executionOptions, suppressRealtime, Map.of());
    }

    /**
     * 合并追加的路由覆写参数并返回新的调度选项实例。
     *
     * @param additionalOverrides 需要追加或覆盖的路由参数；为空时直接返回当前实例
     * @return 合并后的调度选项
     */
    public RunDispatchOptions withRoutingOverrides(
            @Nullable Map<String, Object> additionalOverrides) {
        if (additionalOverrides == null || additionalOverrides.isEmpty()) {
            return this;
        }
        Map<String, Object> merged = new LinkedHashMap<>(routingOverrides);
        merged.putAll(additionalOverrides);
        return new RunDispatchOptions(executionOptions, suppressRealtime, merged);
    }
}
