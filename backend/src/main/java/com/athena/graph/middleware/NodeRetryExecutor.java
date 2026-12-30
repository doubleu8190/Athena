package com.athena.graph.middleware;

import com.athena.config.properties.GraphWorkerProperties;
import com.athena.graph.core.GraphCancelledException;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.GraphLeaseLostException;
import com.athena.graph.core.GraphShutdownException;
import com.athena.graph.core.NodeOutcome;

import org.springframework.lang.Nullable;

import java.io.IOException;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 节点重试与降级执行器。按配置的最大重试次数与指数退避策略重试瞬态错误，并在重试耗尽且配置降级回调时执行降级。
 *
 * <p>{@link GraphCancelledException}、{@link GraphLeaseLostException} 与 {@link
 * GraphShutdownException} 直接透传，不触发重试或降级。
 */
public final class NodeRetryExecutor {

    private static final int MAX_BACKOFF_SHIFT = 6;
    private static final Set<String> TRANSIENT_ERROR_CODES =
            Set.of(
                    "transient",
                    "timeout",
                    "rate_limit",
                    "rate_limited",
                    "service_unavailable",
                    "network_error",
                    "upstream_unavailable");

    private final int maxRetries;
    private final long initialBackoffMillis;
    private final Predicate<RuntimeException> retryablePredicate;
    private final @Nullable BiFunction<NodeInvocation, RuntimeException, NodeOutcome> fallback;

    /**
     * 构造节点重试执行器。
     *
     * @param maxRetries 最大重试次数（小于 0 时钳制为 0）
     * @param initialBackoffMillis 初始退避毫秒数（小于 0 时钳制为 0）
     * @param retryablePredicate 判定异常是否可重试的谓词，不允许为 {@code null}
     * @param fallback 重试耗尽后的可选降级回调；为 {@code null} 时抛出末次异常
     */
    public NodeRetryExecutor(
            int maxRetries,
            long initialBackoffMillis,
            Predicate<RuntimeException> retryablePredicate,
            @Nullable BiFunction<NodeInvocation, RuntimeException, NodeOutcome> fallback) {
        this.maxRetries = Math.max(0, maxRetries);
        this.initialBackoffMillis = Math.max(0L, initialBackoffMillis);
        this.retryablePredicate =
                Objects.requireNonNull(retryablePredicate, "retryablePredicate must not be null");
        this.fallback = fallback;
    }

    /**
     * 依据 {@link GraphWorkerProperties} 配置边界创建默认重试执行器。
     *
     * @param properties 图 Worker 配置属性
     * @return 使用配置重试参数且判定瞬态错误的执行器实例
     */
    public static NodeRetryExecutor fromProperties(GraphWorkerProperties properties) {
        Objects.requireNonNull(properties, "properties must not be null");
        return new NodeRetryExecutor(
                properties.nodeMaxRetries(),
                properties.nodeInitialBackoffMillis(),
                NodeRetryExecutor::isTransientError,
                null);
    }

    /**
     * 返回基于 {@link GraphWorkerProperties#defaults()} 的默认重试执行器。
     *
     * @return 默认重试执行器实例
     */
    public static NodeRetryExecutor defaults() {
        return fromProperties(GraphWorkerProperties.defaults());
    }

    /**
     * 判断运行时异常是否属于可重试的瞬态错误。
     *
     * @param error 待判定的运行时异常，允许为 {@code null}
     * @return 异常错误码命中瞬态集合或原因链包含 {@link IOException} 时返回 {@code true}
     */
    public static boolean isTransientError(@Nullable RuntimeException error) {
        if (error == null) {
            return false;
        }
        if (error instanceof GraphExecutionException gee && gee.errorCode() != null) {
            String code = gee.errorCode().trim().toLowerCase(Locale.ROOT);
            if (TRANSIENT_ERROR_CODES.contains(code)) {
                return true;
            }
        }
        Throwable cause = error.getCause();
        while (cause != null) {
            if (cause instanceof IOException) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    /**
     * 返回生效的最大重试次数。
     *
     * @return 最大重试次数
     */
    public int maxRetries() {
        return maxRetries;
    }

    /**
     * 返回生效的初始退避毫秒数。
     *
     * @return 初始退避毫秒数
     */
    public long initialBackoffMillis() {
        return initialBackoffMillis;
    }

    /**
     * 返回是否配置了降级回调。
     *
     * @return 配置了降级回调时返回 {@code true}
     */
    public boolean hasFallback() {
        return fallback != null;
    }

    /**
     * 执行带重试与可选降级的节点动作。
     *
     * @param invocation 当前节点调用上下文
     * @param attemptAction 单次节点执行动作
     * @return 成功或降级后的节点执行结果
     * @throws GraphCancelledException 退避期间线程被中断（已恢复中断标志）或动作抛出取消异常时抛出
     * @throws GraphLeaseLostException 动作抛出租约丢失异常时直接透传
     * @throws GraphShutdownException 动作抛出 Worker 关闭异常时直接透传
     */
    public NodeOutcome execute(NodeInvocation invocation, Supplier<NodeOutcome> attemptAction) {
        return execute(invocation, attemptAction, null);
    }

    /**
     * 执行带重试、可选降级与降级装饰器的节点动作。
     *
     * @param invocation 当前节点调用上下文
     * @param attemptAction 单次节点执行动作
     * @param fallbackDecorator 可选的降级执行包装器（例如注入遥测追踪）；为 {@code null} 时直接调用降级回调
     * @return 成功或降级后的节点执行结果
     * @throws GraphCancelledException 退避期间线程被中断（已恢复中断标志）或动作抛出取消异常时抛出
     * @throws GraphLeaseLostException 动作抛出租约丢失异常时直接透传
     * @throws GraphShutdownException 动作抛出 Worker 关闭异常时直接透传
     */
    public NodeOutcome execute(
            NodeInvocation invocation,
            Supplier<NodeOutcome> attemptAction,
            @Nullable
                    BiFunction<NodeInvocation, Supplier<NodeOutcome>, NodeOutcome>
                            fallbackDecorator) {
        RuntimeException lastError = null;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                return attemptAction.get();
            } catch (GraphCancelledException
                    | GraphLeaseLostException
                    | GraphShutdownException fatal) {
                throw fatal;
            } catch (RuntimeException e) {
                lastError = e;
                if (attempt >= maxRetries || !retryablePredicate.test(e)) {
                    break;
                }
                backoff(attempt);
            }
        }
        if (fallback != null && lastError != null) {
            RuntimeException failure = lastError;
            Supplier<NodeOutcome> fallbackAction = () -> fallback.apply(invocation, failure);
            return fallbackDecorator != null
                    ? fallbackDecorator.apply(invocation, fallbackAction)
                    : fallbackAction.get();
        }
        throw lastError;
    }

    private void backoff(int attempt) {
        if (initialBackoffMillis <= 0L) {
            return;
        }
        long multiplier = 1L << Math.min(attempt, MAX_BACKOFF_SHIFT);
        long delayMs =
                initialBackoffMillis > Long.MAX_VALUE / multiplier
                        ? Long.MAX_VALUE
                        : initialBackoffMillis * multiplier;
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new GraphCancelledException("Interrupted during node retry backoff");
        }
    }
}
