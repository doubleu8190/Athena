package com.athena.graph.middleware;

import com.athena.graph.core.GraphCancelledException;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.GraphLeaseLostException;
import com.athena.graph.core.GraphShutdownException;
import com.athena.graph.core.NodeOutcome;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Predicate;

public final class RetryAndFallbackInterceptor implements NodeInterceptor {

    private static final Set<String> TRANSIENT_ERROR_CODES = Set.of(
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
    private final BiFunction<NodeInvocation, RuntimeException, NodeOutcome> fallback;

    public RetryAndFallbackInterceptor(
            int maxRetries,
            long initialBackoffMillis,
            Predicate<RuntimeException> retryablePredicate,
            BiFunction<NodeInvocation, RuntimeException, NodeOutcome> fallback) {
        this.maxRetries = Math.max(0, maxRetries);
        this.initialBackoffMillis = Math.max(0L, initialBackoffMillis);
        this.retryablePredicate = retryablePredicate != null ? retryablePredicate : e -> true;
        this.fallback = fallback;
    }

    public static RetryAndFallbackInterceptor defaults() {
        return new RetryAndFallbackInterceptor(
                2, 200L, RetryAndFallbackInterceptor::isTransientError, null);
    }

    public static boolean isTransientError(RuntimeException error) {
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

    @Override
    public NodeOutcome intercept(NodeInvocation invocation, NodeInvocationChain next) {
        RuntimeException lastError = null;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                return next.proceed(invocation);
            } catch (GraphCancelledException | GraphLeaseLostException | GraphShutdownException fatal) {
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
            return fallback.apply(invocation, lastError);
        }
        throw lastError;
    }

    private void backoff(int attempt) {
        if (initialBackoffMillis <= 0L) {
            return;
        }
        long delayMs = initialBackoffMillis * (1L << Math.min(attempt, 6));
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new GraphCancelledException("Interrupted during node retry backoff");
        }
    }
}
