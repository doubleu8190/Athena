package com.athena.graph.runtime;

import com.athena.graph.middleware.StepTelemetryCollector;

/**
 * 图运行执行期的事件输出与遥测收集组件。
 *
 * @param streamSink 实时流事件输出汇；为 {@code null} 时回退为 {@link GraphStreamSink#NOOP}
 * @param telemetryCollector 步骤遥测收集器；为 {@code null} 时新建独立实例
 */
public record ExecutionObservability(
        GraphStreamSink streamSink, StepTelemetryCollector telemetryCollector) {

    /** 规范化可空的流输出汇与遥测收集器。 */
    public ExecutionObservability {
        streamSink = streamSink == null ? GraphStreamSink.NOOP : streamSink;
        telemetryCollector =
                telemetryCollector == null ? new StepTelemetryCollector() : telemetryCollector;
    }

    /**
     * 创建不输出事件且持有独立遥测收集器的观测对象。
     *
     * @return 新的空观测对象实例
     */
    public static ExecutionObservability noop() {
        return new ExecutionObservability(GraphStreamSink.NOOP, new StepTelemetryCollector());
    }
}
